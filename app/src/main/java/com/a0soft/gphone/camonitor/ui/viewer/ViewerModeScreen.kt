package com.a0soft.gphone.camonitor.ui.viewer

import android.view.ViewGroup
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.a0soft.gphone.camonitor.CamMonitorApp
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset
import com.a0soft.gphone.camonitor.data.model.NightModeSetting
import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.model.ViewerConnectionProgress
import com.a0soft.gphone.camonitor.data.model.ViewerConnectionStep
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import com.a0soft.gphone.camonitor.data.signaling.MqttSignalingClient
import com.a0soft.gphone.camonitor.log.AppLogger
import com.a0soft.gphone.camonitor.service.CameraMonitorService
import com.a0soft.gphone.camonitor.ui.common.AudioRoutingManager
import com.a0soft.gphone.camonitor.ui.common.TooltipIconButton
import android.widget.Toast
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackClassFilter
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackController
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackNotice
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackPhase
import com.a0soft.gphone.camonitor.ui.tracking.ActiveTrackOverlay
import com.a0soft.gphone.camonitor.ui.tracking.ActiveTrackStatusPill
import com.a0soft.gphone.camonitor.ui.gimbal.GimbalOverlayCard
import com.a0soft.gphone.camonitor.ui.home.CameraConnectionHistory
import com.a0soft.gphone.camonitor.ui.home.sanitizeDeviceName
import com.a0soft.gphone.camonitor.ui.common.BatteryHelper
import com.a0soft.gphone.camonitor.ui.common.BatteryInfo
import com.a0soft.gphone.camonitor.ui.theme.StatusLive
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.webrtc.*

sealed interface ViewerConnectionState {
    object Connecting : ViewerConnectionState
    object NoCamera : ViewerConnectionState
    object InitFailed : ViewerConnectionState
    object WaitingResponse : ViewerConnectionState
    object StartingStream : ViewerConnectionState
    data class CameraTimeout(val timeoutSec: Int = ViewerConnectionProgress.DEFAULT_TIMEOUT_SEC) : ViewerConnectionState
    data class Rejected(val reason: String) : ViewerConnectionState
    object Live : ViewerConnectionState
    object Failed : ViewerConnectionState
    object Disconnected : ViewerConnectionState
}

@Composable
fun ViewerModeScreen(
    onExitViewerMode: () -> Unit,
    selectedDeviceId: String? = null
) {
    val coroutineScope = rememberCoroutineScope()
    val app = remember { CamMonitorApp.instance }
    val securityRepo = app.securityRepository
    val signalingClient = app.signalingClient
    val webRtcManager = app.webRtcManager
    val context = LocalContext.current

    val pairedCameras = remember { securityRepo.getPairedCameras() }
    val targetCamera = remember(selectedDeviceId) {
        if (selectedDeviceId != null) {
            pairedCameras.find { it.deviceId == selectedDeviceId } ?: pairedCameras.firstOrNull()
        } else {
            pairedCameras.firstOrNull()
        }
    }

    var cameraName by remember { mutableStateOf(targetCamera?.name ?: "") }
    var connectionState by remember { mutableStateOf<ViewerConnectionState>(ViewerConnectionState.Connecting) }
    var connectionProgress by remember {
        mutableStateOf(
            ViewerConnectionProgress(
                typicalConnectMs = targetCamera?.let { securityRepo.getTypicalConnectDurationMs(it.deviceId) }
            )
        )
    }
    var connectStartTimeMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var stepStartTimeMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var hasRenderedFirstFrame by remember { mutableStateOf(false) }
    var rotationDegrees by remember { mutableFloatStateOf(0f) }
    var isAspectFit by remember { mutableStateOf(true) }
    var videoAspectRatio by remember { mutableStateOf<Float?>(null) }
    var isControlsVisible by remember { mutableStateOf(true) }
    val remoteFps by webRtcManager.remoteStreamFps.collectAsState()
    var streamFps by remember { mutableIntStateOf(20) }

    LaunchedEffect(remoteFps) {
        streamFps = remoteFps
    }

    val displayName = cameraName.ifEmpty { stringResource(R.string.camera_default_name) }
    val connectionStatus = when (val s = connectionState) {
        ViewerConnectionState.Connecting -> stringResource(R.string.viewer_status_connecting)
        ViewerConnectionState.NoCamera -> stringResource(R.string.viewer_status_no_camera)
        ViewerConnectionState.InitFailed -> stringResource(R.string.viewer_status_init_failed)
        ViewerConnectionState.WaitingResponse -> stringResource(R.string.viewer_status_waiting_response)
        ViewerConnectionState.StartingStream -> stringResource(R.string.viewer_status_starting_stream)
        is ViewerConnectionState.CameraTimeout -> stringResource(R.string.viewer_status_camera_timeout, s.timeoutSec)
        is ViewerConnectionState.Rejected -> stringResource(R.string.viewer_status_camera_rejected, s.reason)
        ViewerConnectionState.Live -> stringResource(R.string.viewer_status_live, streamFps)
        ViewerConnectionState.Failed -> stringResource(R.string.viewer_status_connection_failed)
        ViewerConnectionState.Disconnected -> stringResource(R.string.viewer_status_disconnected)
    }
    val isLive = connectionState is ViewerConnectionState.Live
    val isConnecting = connectionState is ViewerConnectionState.Connecting ||
        connectionState is ViewerConnectionState.StartingStream ||
        connectionState is ViewerConnectionState.WaitingResponse

    fun completeConnectionToLive() {
        if (connectionState is ViewerConnectionState.Live) return
        val now = System.currentTimeMillis()
        val step4Dur = (now - stepStartTimeMs).coerceAtLeast(50L)
        val totalDur = (now - connectStartTimeMs).coerceAtLeast(100L)
        connectionProgress = connectionProgress.copy(
            step4DurationMs = connectionProgress.step4DurationMs ?: step4Dur
        )
        targetCamera?.let { cam ->
            securityRepo.recordConnectDurationMs(cam.deviceId, totalDur)
            CameraConnectionHistory.recordConnection(context, cam.deviceId, now)
        }
        connectionState = ViewerConnectionState.Live
        AppLogger.i("ViewerMode", "Stream transitioned to LIVE (totalConnectDuration=${totalDur}ms)")
    }
    var isAudioEnabled by remember { mutableStateOf(securityRepo.isViewerAudioPlaybackEnabled()) }
    var isTorchActive by remember { mutableStateOf(false) }
    var isPttPressed by remember { mutableStateOf(false) }
    var hasSymmetricNatError by remember { mutableStateOf(false) }
    var nightModeSetting by remember { mutableStateOf(securityRepo.getNightModeSetting()) }
    var isCameraNightActive by remember { mutableStateOf(false) }
    var gimbalStatus by remember(targetCamera?.deviceId) {
        mutableStateOf(
            ControlCommand.GimbalStatus(
                available = false,
                state = ControlCommand.GimbalStatus.STATE_UNAVAILABLE
            )
        )
    }
    var isGimbalPanelOpen by remember(targetCamera?.deviceId) { mutableStateOf(false) }
    var isGimbalDragging by remember(targetCamera?.deviceId) { mutableStateOf(false) }
    var gimbalSpeedPreset by remember(targetCamera?.deviceId) {
        val saved = context.getSharedPreferences("cammonitor_ui_prefs", Context.MODE_PRIVATE)
            .getString("viewer_gimbal_speed_${targetCamera?.deviceId ?: ""}", null)
        mutableStateOf(GimbalSpeedPreset.fromWire(saved) ?: GimbalSpeedPreset.MEDIUM)
    }
    var gimbalSpeedInitializedFromCamera by remember(targetCamera?.deviceId) {
        val hasLocal = context.getSharedPreferences("cammonitor_ui_prefs", Context.MODE_PRIVATE)
            .contains("viewer_gimbal_speed_${targetCamera?.deviceId ?: ""}")
        mutableStateOf(hasLocal)
    }
    val activeTrackController = remember(targetCamera?.deviceId) {
        ActiveTrackController(
            context = context,
            onSendCommand = { cmd ->
                targetCamera?.let { cam ->
                    webRtcManager.sendDataChannelCommand(cam.deviceId, cmd)
                }
            }
        )
    }
    DisposableEffect(activeTrackController) {
        onDispose {
            activeTrackController.dispose()
        }
    }
    val activeTrackUiState by activeTrackController.uiState.collectAsState()
    val isActiveTrackOn = activeTrackUiState.phase != ActiveTrackPhase.OFF
    val density = LocalDensity.current
    var topHudHeightPx by remember { mutableIntStateOf(0) }
    var compactBatteryHeightPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(rotationDegrees, activeTrackController) {
        activeTrackController.currentUserRotationDeg = rotationDegrees.toInt()
    }

    val activeTrackInitFailedMsg = stringResource(R.string.active_track_init_failed)
    LaunchedEffect(activeTrackUiState.notice, activeTrackInitFailedMsg) {
        if (activeTrackUiState.notice == ActiveTrackNotice.INIT_FAILED) {
            Toast.makeText(
                context,
                activeTrackInitFailedMsg,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    DisposableEffect(activeTrackController, isActiveTrackOn) {
        if (isActiveTrackOn) {
            webRtcManager.remoteFrameSampler = { frame, effRot ->
                activeTrackController.onVideoFrame(frame, effRot)
            }
        } else {
            webRtcManager.remoteFrameSampler = null
        }
        onDispose {
            webRtcManager.remoteFrameSampler = null
        }
    }

    val activity = context as? Activity
    val prefs = remember { context.getSharedPreferences("cammonitor_ui_prefs", Context.MODE_PRIVATE) }
    var showMicPermissionDialog by remember { mutableStateOf(false) }
    var isMicPermanentlyDenied by remember { mutableStateOf(false) }
    var reconnectTrigger by remember { mutableIntStateOf(0) }
    var preferredBrokerOverride by remember { mutableStateOf<String?>(null) }

    fun checkIsMicPermanentlyDenied(): Boolean {
        val hasRequested = prefs.getBoolean("has_requested_${Manifest.permission.RECORD_AUDIO}", false)
        return hasRequested && (activity?.let {
            !ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO)
        } ?: false)
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            showMicPermissionDialog = false
            reconnectTrigger++
        } else {
            isMicPermanentlyDenied = checkIsMicPermanentlyDenied()
            showMicPermissionDialog = true
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var hadMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                activeTrackController.turnOff(sendStop = true)
            } else if (event == Lifecycle.Event.ON_RESUME) {
                val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    showMicPermissionDialog = false
                    if (!hadMicPermission && !webRtcManager.isViewerAudioTrackActive) {
                        reconnectTrigger++
                    }
                    hadMicPermission = true
                } else {
                    hadMicPermission = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    var paBatteryInfo by remember { mutableStateOf<BatteryInfo?>(null) }
    var pbBatteryInfo by remember { mutableStateOf(BatteryHelper.getBatteryInfo(context)) }

    var surfaceRenderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    var isUserExited by remember { mutableStateOf(false) }
    var activePeerGeneration by remember(targetCamera?.deviceId) { mutableLongStateOf(0L) }

    fun resetGimbalState(sendStop: Boolean = false) {
        activeTrackController.turnOff(sendStop = sendStop)
        if (sendStop && (isGimbalDragging || isGimbalPanelOpen)) {
            targetCamera?.let {
                webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalStop)
            }
        }
        isGimbalDragging = false
        isGimbalPanelOpen = false
        gimbalStatus = ControlCommand.GimbalStatus(
            available = false,
            state = ControlCommand.GimbalStatus.STATE_UNAVAILABLE
        )
    }

    fun cleanupViewerResources() {
        activePeerGeneration = 0L
        resetGimbalState(sendStop = true)
        webRtcManager.stopViewerAudioCapture()
        AudioRoutingManager.restoreNormalMode(context)
        if (CameraMonitorService.isRunning) {
            targetCamera?.deviceId?.let { webRtcManager.closePeer(it) }
        } else {
            webRtcManager.closeAll()
        }
        if (CameraMonitorService.isRunning) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    signalingClient.refreshSubscriptions()
                } catch (_: Exception) {}
            }
        } else {
            // Bump signaling epoch synchronously on Main thread BEFORE navigating away so a
            // rapid Back -> switch camera cannot have this old stop kill the next camera's MQTT.
            signalingClient.stopListeningAsync()
        }
    }

    fun exitViewer() {
        if (isUserExited) return
        isUserExited = true
        cleanupViewerResources()
        onExitViewerMode()
    }

    BackHandler {
        exitViewer()
    }

    // Sync audio playback enabled state to WebRTC manager
    LaunchedEffect(isAudioEnabled) {
        webRtcManager.setRemoteAudioEnabled(isAudioEnabled)
        if (isAudioEnabled) {
            AudioRoutingManager.routeToSpeaker(context, adjustVolume = true)
        }
    }

    // Auto-hide controls timer (paused while actively dragging the gimbal joystick)
    LaunchedEffect(isControlsVisible, isGimbalDragging) {
        if (isControlsVisible && !isGimbalDragging) {
            delay(5.seconds)
            if (!isGimbalDragging) {
                isControlsVisible = false
            }
        }
    }

    // Ensure remoteRenderer is always attached when surfaceRenderer is available
    LaunchedEffect(surfaceRenderer) {
        surfaceRenderer?.let {
            webRtcManager.attachRemoteRenderer(it)
        }
    }

    // Connect to camera on launch and on reconnectTrigger
    LaunchedEffect(targetCamera, reconnectTrigger) {
        val effectScope = this
        if (targetCamera == null) {
            connectionState = ViewerConnectionState.NoCamera
            AppLogger.w("ViewerMode", "No paired camera found in repository")
            return@LaunchedEffect
        }
        if (isUserExited) return@LaunchedEffect

        activePeerGeneration = 0L
        resetGimbalState(sendStop = true)
        webRtcManager.closePeer(targetCamera.deviceId)
        surfaceRenderer?.let { webRtcManager.attachRemoteRenderer(it) }
        val startTime = System.currentTimeMillis()
        connectStartTimeMs = startTime
        stepStartTimeMs = startTime
        hasRenderedFirstFrame = false
        hasSymmetricNatError = false
        connectionState = ViewerConnectionState.Connecting
        connectionProgress = ViewerConnectionProgress(
            currentStep = ViewerConnectionStep.CONNECTING_NETWORK,
            typicalConnectMs = securityRepo.getTypicalConnectDurationMs(targetCamera.deviceId)
        )

        val attemptSid = CryptoUtils.generateSessionId()
        val brokerToUse = preferredBrokerOverride ?: targetCamera.broker
        AppLogger.i("ViewerMode", "Starting WebRTC connection to camera: ${targetCamera.name} (${targetCamera.deviceId}) (trigger=$reconnectTrigger, sid=$attemptSid, broker=${brokerToUse ?: "default"})")
        var isMqttListening = if (preferredBrokerOverride != null) {
            signalingClient.forceReconnect(brokerToUse)
        } else {
            signalingClient.startListening(brokerToUse)
        }
        if (!isMqttListening && !isUserExited) {
            AppLogger.w("ViewerMode", "Initial startListening failed for ${targetCamera.name}; retrying once with forceReconnect")
            isMqttListening = signalingClient.forceReconnect(brokerToUse)
        }
        if (!isMqttListening) {
            if (!isUserExited) {
                AppLogger.e("ViewerMode", "Signaling connection failed for ${targetCamera.name}; waiting for reconnect")
                connectionState = ViewerConnectionState.Disconnected
            }
            return@LaunchedEffect
        }
        val afterMqttTime = System.currentTimeMillis()
        val step1Dur = (afterMqttTime - stepStartTimeMs).coerceAtLeast(50L)
        stepStartTimeMs = afterMqttTime
        connectionProgress = connectionProgress.copy(
            currentStep = ViewerConnectionStep.REACHING_CAMERA,
            step1DurationMs = step1Dur,
            attempt = 1,
            remainingTimeoutSec = ViewerConnectionProgress.DEFAULT_TIMEOUT_SEC
        )
        AppLogger.i("ViewerMode", "Signaling client startListening completed (connected=$isMqttListening, step1=${step1Dur}ms, activeBroker=${signalingClient.activeBrokerHostFlow.value})")

        val localIceCandidates = java.util.concurrent.CopyOnWriteArrayList<IceCandidate>()

        val pc = webRtcManager.createPeerConnection(targetCamera.deviceId) { candidate ->
            if (ProtocolV2.isDisallowedLoopbackIceCandidate(candidate.sdp)) {
                return@createPeerConnection
            }
            val typeMatch = Regex("typ\\s+(\\w+)").find(candidate.sdp)?.groupValues?.getOrNull(1) ?: "unknown"
            AppLogger.d("ViewerMode", "Forwarding local ICE candidate to camera: mid=${candidate.sdpMid}, type=$typeMatch")
            if (localIceCandidates.size < ProtocolV2.MAX_ICE_CANDIDATES_PER_PEER) {
                localIceCandidates.add(candidate)
            }
            val iceMsg = SignalingMessage.IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp, sid = attemptSid)
            effectScope.launch {
                val sent = signalingClient.sendPairedMessage(targetCamera, iceMsg)
                AppLogger.d("ViewerMode", "Sent ICE candidate to camera (success=$sent, mid=${candidate.sdpMid})")
            }
        } ?: run {
            AppLogger.e("ViewerMode", "Failed creating PeerConnection for ${targetCamera.deviceId}")
            connectionState = ViewerConnectionState.InitFailed
            return@LaunchedEffect
        }
        val attemptGen = webRtcManager.getPeerConnectionGeneration(targetCamera.deviceId)
        activePeerGeneration = attemptGen

        // Explicit Unified Plan transceivers: Video (mid=0, RECV_ONLY), Audio (mid=1, SEND_RECV)
        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        val pttAudioTrack = webRtcManager.startViewerAudioCapture()
        if (pttAudioTrack != null) {
            pc.addTransceiver(
                pttAudioTrack,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV)
            )
            AppLogger.i("ViewerMode", "Added SEND_RECV audio transceiver with viewer PTT track")
        } else {
            pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
            AppLogger.w("ViewerMode", "Viewer PTT track was null, falling back to RECV_ONLY audio")
        }

        webRtcManager.createDataChannelForSender(targetCamera.deviceId)

        val localOfferDesc = java.util.concurrent.atomic.AtomicReference<SessionDescription?>(null)

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                try {
                    val elapsed = System.currentTimeMillis() - startTime
                    AppLogger.i("ViewerMode", "Local Offer created (+${elapsed}ms, SDP size=${desc.description.length} chars). Setting local description...")
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            try {
                                val setElapsed = System.currentTimeMillis() - startTime
                                AppLogger.i("ViewerMode", "Local Offer set successfully (+${setElapsed}ms), transmitting to camera: ${targetCamera.deviceId}")
                                localOfferDesc.set(desc)
                                val offerMsg = SignalingMessage.Offer(desc.description, sid = attemptSid)
                                effectScope.launch {
                                    val sent = signalingClient.sendPairedMessage(targetCamera, offerMsg)
                                    AppLogger.i("ViewerMode", "Transmitted initial Offer to camera (success=$sent, sid=$attemptSid)")
                                }
                            } catch (t: Throwable) {
                                AppLogger.e("ViewerMode", "Error in setLocalDescription.onSetSuccess", t)
                            }
                        }
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetFailure(err: String?) { AppLogger.e("ViewerMode", "Failed setting local offer: $err") }
                        override fun onCreateFailure(err: String?) {}
                    }, desc)
                } catch (t: Throwable) {
                    AppLogger.e("ViewerMode", "Error in createOffer.onCreateSuccess", t)
                }
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) { AppLogger.e("ViewerMode", "Failed creating offer: $err") }
            override fun onSetFailure(err: String?) {}
        }, MediaConstraints())

        val isRemoteDescriptionSet = java.util.concurrent.atomic.AtomicBoolean(false)

        // Bounded 15-second countdown ticker while reaching camera
        val countdownJob = effectScope.launch {
            var remaining = ViewerConnectionProgress.DEFAULT_TIMEOUT_SEC
            while (isActive && !isRemoteDescriptionSet.get() && remaining > 0) {
                delay(1.seconds)
                if (!isRemoteDescriptionSet.get()) {
                    remaining--
                    connectionProgress = connectionProgress.copy(remainingTimeoutSec = remaining)
                }
            }
            if (isActive && !isRemoteDescriptionSet.get() && remaining <= 0) {
                AppLogger.w("ViewerMode", "Camera did not respond within ${ViewerConnectionProgress.DEFAULT_TIMEOUT_SEC}s; transitioning to CameraTimeout")
                connectionState = ViewerConnectionState.CameraTimeout(ViewerConnectionProgress.DEFAULT_TIMEOUT_SEC)
                delay(10.seconds)
                if (isActive && !isUserExited && connectionState is ViewerConnectionState.CameraTimeout) {
                    val altBroker = MqttSignalingClient.alternateBrokerHost(signalingClient.activeBrokerHostFlow.value)
                    if (altBroker != null) {
                        preferredBrokerOverride = altBroker
                        AppLogger.i("ViewerMode", "Auto-retrying after CameraTimeout on alternate broker: $altBroker")
                    } else {
                        AppLogger.i("ViewerMode", "Auto-retrying after CameraTimeout...")
                    }
                    reconnectTrigger++
                }
            }
        }

        // Periodic Offer retry while waiting for camera to come online / answer (bounded to maxAttempts)
        val retryJob = effectScope.launch {
            var attempt = 1
            while (isActive && !isRemoteDescriptionSet.get() && attempt < ViewerConnectionProgress.DEFAULT_MAX_ATTEMPTS) {
                delay(ViewerConnectionProgress.OFFER_RETRY_INTERVAL_MS.milliseconds)
                val offer = localOfferDesc.get()
                if (!isRemoteDescriptionSet.get() && offer != null && connectionState !is ViewerConnectionState.CameraTimeout) {
                    attempt++
                    connectionProgress = connectionProgress.copy(attempt = attempt)
                    val elapsed = System.currentTimeMillis() - startTime
                    val candidatesSnapshot = ArrayList(localIceCandidates)
                    AppLogger.i("ViewerMode", "Waiting for camera answer (+${elapsed}ms); re-transmitting Offer (attempt #$attempt/${ViewerConnectionProgress.DEFAULT_MAX_ATTEMPTS}) and ${candidatesSnapshot.size} local ICE candidates...")
                    val offerMsg = SignalingMessage.Offer(offer.description, sid = attemptSid)
                    val sent = signalingClient.sendPairedMessage(targetCamera, offerMsg)
                    AppLogger.i("ViewerMode", "Re-transmitted Offer (attempt #$attempt, sent=$sent)")
                    candidatesSnapshot.forEach { cand ->
                        launch {
                            val iceMsg = SignalingMessage.IceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp, sid = attemptSid)
                            val candSent = signalingClient.sendPairedMessage(targetCamera, iceMsg)
                            AppLogger.d("ViewerMode", "Re-transmitted candidate to camera (success=$candSent, mid=${cand.sdpMid})")
                        }
                    }
                    if (attempt >= 2 && webRtcManager.getPeerConnectionState(targetCamera.deviceId) == PeerConnection.PeerConnectionState.NEW) {
                        connectionState = ViewerConnectionState.WaitingResponse
                    }
                }
            }
        }

        // Observe incoming messages (strictly gated by senderId + current attemptSid)
        signalingClient.incomingMessages.collect { (senderId, msg) ->
            if (senderId == targetCamera.deviceId) {
                when (msg) {
                    is SignalingMessage.CameraWaking -> {
                        if (msg.sid != attemptSid) return@collect
                        val elapsed = System.currentTimeMillis() - startTime
                        AppLogger.i("ViewerMode", "Received CameraWaking ACK from camera (+${elapsed}ms)")
                        msg.cameraName?.let { newName ->
                            val sanitized = sanitizeDeviceName(newName).ifEmpty { cameraName }
                            cameraName = sanitized
                        }
                        connectionProgress = connectionProgress.copy(isCameraWakingUp = true)
                    }
                    is SignalingMessage.Answer -> {
                        if (msg.sid != attemptSid) return@collect
                        if (isRemoteDescriptionSet.get()) {
                            AppLogger.d("ViewerMode", "Ignoring duplicate Answer for active attempt (sid=$attemptSid)")
                            return@collect
                        }
                        if (!ProtocolV2.isValidRemoteSdp(msg.sdp)) {
                            AppLogger.w("ViewerMode", "Rejected malformed remote Answer SDP from ${targetCamera.deviceId} (len=${msg.sdp.length})")
                            return@collect
                        }
                        val now = System.currentTimeMillis()
                        val elapsed = now - startTime
                        val step2Dur = (now - stepStartTimeMs).coerceAtLeast(50L)
                        stepStartTimeMs = now
                        securityRepo.updatePairedDeviceBroker(
                            targetCamera.deviceId,
                            PairedDevice.ROLE_CAMERA,
                            signalingClient.activeBrokerHostFlow.value
                        )
                        preferredBrokerOverride = null
                        connectionProgress = connectionProgress.copy(
                            currentStep = ViewerConnectionStep.ESTABLISHING_LINK,
                            step2DurationMs = step2Dur,
                            isCameraWakingUp = false
                        )
                        AppLogger.i("ViewerMode", "Received remote Answer from camera (+${elapsed}ms, step2=${step2Dur}ms, SDP size=${msg.sdp.length} chars). Applying to PeerConnection...")
                        msg.cameraName?.let { newName ->
                            val sanitized = sanitizeDeviceName(newName).ifEmpty { targetCamera.name }
                            cameraName = sanitized
                            val existing = securityRepo.getPairedDevice(targetCamera.deviceId, PairedDevice.ROLE_CAMERA) ?: targetCamera
                            securityRepo.addPairedDevice(existing.copy(name = sanitized, role = PairedDevice.ROLE_CAMERA))
                            AppLogger.i("ViewerMode", "Updated paired camera name from Answer to: $sanitized")
                        }
                        msg.fps?.let { newFps ->
                            streamFps = newFps
                            webRtcManager.setRemoteFps(newFps)
                            AppLogger.i("ViewerMode", "Received stream FPS from Answer: $newFps fps")
                        }
                        retryJob.cancel()
                        countdownJob.cancel()
                        val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, msg.sdp)
                        pc.setRemoteDescription(object : SdpObserver {
                            override fun onSetSuccess() {
                                if (isUserExited ||
                                    webRtcManager.getPeerConnectionGeneration(targetCamera.deviceId) != attemptGen
                                ) {
                                    AppLogger.d(
                                        "ViewerMode",
                                        "Ignoring stale setRemoteDescription.onSetSuccess for ${targetCamera.deviceId} (gen=$attemptGen)"
                                    )
                                    return
                                }
                                isRemoteDescriptionSet.set(true)
                                try {
                                    val setElapsed = System.currentTimeMillis() - startTime
                                    AppLogger.i("ViewerMode", "Remote Answer applied successfully (+${setElapsed}ms). Draining buffered candidates...")
                                    webRtcManager.drainRemoteIceCandidates(targetCamera.deviceId, expectedGeneration = attemptGen)
                                    effectScope.launch {
                                        if (!isUserExited &&
                                            activePeerGeneration == attemptGen &&
                                            connectionState !is ViewerConnectionState.Live
                                        ) {
                                            connectionState = ViewerConnectionState.StartingStream
                                        }
                                    }

                                    val candidatesSnapshot = ArrayList(localIceCandidates)
                                    AppLogger.i("ViewerMode", "Camera answered: transmitting ${candidatesSnapshot.size} local ICE candidates...")
                                    effectScope.launch {
                                        candidatesSnapshot.forEach { cand ->
                                            launch {
                                                val iceMsg = SignalingMessage.IceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp, sid = attemptSid)
                                                val candSent = signalingClient.sendPairedMessage(targetCamera, iceMsg)
                                                AppLogger.d("ViewerMode", "Sent candidate on answer to camera (success=$candSent, mid=${cand.sdpMid})")
                                            }
                                        }
                                    }
                                } catch (t: Throwable) {
                                    AppLogger.e("ViewerMode", "Error in setRemoteDescription.onSetSuccess", t)
                                }
                            }
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetFailure(err: String?) { AppLogger.e("ViewerMode", "Failed setting remote answer: $err") }
                            override fun onCreateFailure(err: String?) {}
                        }, answerDesc)
                    }
                    is SignalingMessage.IceCandidate -> {
                        if (msg.sid != attemptSid) return@collect
                        val typeMatch = Regex("typ\\s+(\\w+)").find(msg.sdp)?.groupValues?.getOrNull(1) ?: "unknown"
                        AppLogger.d("ViewerMode", "Received remote ICE candidate from camera: mid=${msg.sdpMid}, index=${msg.sdpMLineIndex}, type=$typeMatch")
                        val candidate = IceCandidate(msg.sdpMid, msg.sdpMLineIndex, msg.sdp)
                        webRtcManager.addRemoteIceCandidate(targetCamera.deviceId, candidate)
                    }
                    is SignalingMessage.Reject -> {
                        if (msg.sid != attemptSid) return@collect
                        val elapsed = System.currentTimeMillis() - startTime
                        val sanitizedReason = sanitizeDeviceName(msg.reason, maxCodePoints = 64).ifEmpty { "REJECTED" }
                        AppLogger.w("ViewerMode", "Camera rejected connection (+${elapsed}ms): $sanitizedReason")
                        retryJob.cancel()
                        countdownJob.cancel()
                        connectionState = ViewerConnectionState.Rejected(sanitizedReason)
                    }
                    else -> {}
                }
            }
        }
    }

    // Observe DataChannel commands strictly from the active target camera
    LaunchedEffect(targetCamera?.deviceId) {
        val expectedPeerId = targetCamera?.deviceId ?: return@LaunchedEffect
        webRtcManager.dataChannelCommands.collect { (peerId, cmd) ->
            if (peerId != expectedPeerId) return@collect
            when (cmd) {
                is ControlCommand.Rename -> {
                    val sanitized = sanitizeDeviceName(cmd.name).ifEmpty { cameraName }
                    cameraName = sanitized
                    // Update local storage
                    val existing = securityRepo.getPairedDevice(peerId, PairedDevice.ROLE_CAMERA) ?: targetCamera
                    securityRepo.addPairedDevice(existing.copy(name = sanitized, role = PairedDevice.ROLE_CAMERA))
                    AppLogger.i("ViewerMode", "Updated paired camera name from DataChannel to: $sanitized")
                }
                is ControlCommand.Battery -> {
                    paBatteryInfo = BatteryInfo(cmd.percentage, cmd.isCharging)
                }
                is ControlCommand.NightModeReport -> {
                    try {
                        val mode = NightModeSetting.valueOf(cmd.mode)
                        nightModeSetting = mode
                        securityRepo.setNightModeSetting(mode)
                    } catch (_: Exception) {}
                    isCameraNightActive = cmd.isNightActive
                    AppLogger.i("ViewerMode", "Received NightModeReport from camera: mode=${cmd.mode}, active=${cmd.isNightActive}")
                }
                is ControlCommand.FpsReport -> {
                    streamFps = cmd.fps
                    webRtcManager.setRemoteFps(cmd.fps)
                    AppLogger.i("ViewerMode", "Received FpsReport from camera: ${cmd.fps} fps")
                }
                is ControlCommand.TorchReport -> {
                    isTorchActive = cmd.enabled
                    AppLogger.i("ViewerMode", "Received TorchReport from camera: enabled=${cmd.enabled}")
                }
                is ControlCommand.GimbalStatus -> {
                    gimbalStatus = cmd
                    activeTrackController.onGimbalStatus(cmd)
                    if (!cmd.available) {
                        isGimbalPanelOpen = false
                        isGimbalDragging = false
                    } else if (!gimbalSpeedInitializedFromCamera) {
                        GimbalSpeedPreset.fromWire(cmd.speed)?.let { gimbalSpeedPreset = it }
                        gimbalSpeedInitializedFromCamera = true
                    }
                }
                else -> {}
            }
        }
    }

    // Periodically poll local battery and query PA battery
    LaunchedEffect(targetCamera) {
        while (isActive) {
            pbBatteryInfo = BatteryHelper.getBatteryInfo(context)
            if (targetCamera != null) {
                webRtcManager.sendDataChannelCommand(targetCamera.deviceId, ControlCommand.QueryBattery)
            }
            delay(15.seconds)
        }
    }

    // Observe WebRTC connection state strictly scoped to the active camera and PeerConnection generation
    LaunchedEffect(targetCamera?.deviceId) {
        val expectedPeerId = targetCamera?.deviceId ?: return@LaunchedEffect
        webRtcManager.peerConnectionState.collect { event ->
            if (event.peerId != expectedPeerId ||
                event.generation == 0L ||
                event.generation != activePeerGeneration
            ) {
                return@collect
            }
            val state = event.state
            AppLogger.i("ViewerMode", "WebRTC PeerConnectionState changed for $expectedPeerId (gen=${event.generation}): $state")
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    val now = System.currentTimeMillis()
                    val step3Dur = (now - stepStartTimeMs).coerceAtLeast(50L)
                    stepStartTimeMs = now
                    connectionProgress = connectionProgress.copy(
                        currentStep = ViewerConnectionStep.STARTING_VIDEO,
                        step1DurationMs = connectionProgress.step1DurationMs ?: 100L,
                        step2DurationMs = connectionProgress.step2DurationMs ?: 200L,
                        step3DurationMs = step3Dur
                    )
                    hasSymmetricNatError = false
                    if (hasRenderedFirstFrame) {
                        completeConnectionToLive()
                    } else {
                        val connectedGen = event.generation
                        coroutineScope.launch {
                            delay(ViewerConnectionProgress.FIRST_FRAME_FALLBACK_TIMEOUT_MS.milliseconds)
                            if (!isUserExited &&
                                connectedGen == activePeerGeneration &&
                                webRtcManager.getPeerConnectionState(expectedPeerId) == PeerConnection.PeerConnectionState.CONNECTED
                            ) {
                                completeConnectionToLive()
                            }
                        }
                    }
                    coroutineScope.launch {
                        delay(500.milliseconds)
                        webRtcManager.sendDataChannelCommand(expectedPeerId, ControlCommand.QueryBattery)
                        delay(1500.milliseconds)
                        webRtcManager.sendDataChannelCommand(expectedPeerId, ControlCommand.QueryBattery)
                    }
                }
                PeerConnection.PeerConnectionState.CONNECTING -> {
                    if (connectionState !is ViewerConnectionState.StartingStream) {
                        connectionState = ViewerConnectionState.Connecting
                    }
                }
                PeerConnection.PeerConnectionState.FAILED -> {
                    resetGimbalState(sendStop = false)
                    connectionState = ViewerConnectionState.Failed
                    hasSymmetricNatError = true
                    val localNetDenied = Build.VERSION.SDK_INT >= 37 &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) != PackageManager.PERMISSION_GRANTED
                    if (localNetDenied) {
                        AppLogger.e("ViewerMode", "WebRTC connection failed: Android 17 ACCESS_LOCAL_NETWORK permission is denied")
                    } else {
                        AppLogger.e("ViewerMode", "WebRTC connection failed (potential symmetric NAT traversal failure or peer local network permission denied)")
                    }
                }
                PeerConnection.PeerConnectionState.DISCONNECTED -> {
                    resetGimbalState(sendStop = false)
                    connectionState = ViewerConnectionState.Disconnected
                    AppLogger.w("ViewerMode", "WebRTC connection disconnected, scheduling auto-reconnect in 3s")
                    if (!isUserExited) {
                        coroutineScope.launch {
                            delay(3.seconds)
                            if (!isUserExited && connectionState is ViewerConnectionState.Disconnected) {
                                AppLogger.i("ViewerMode", "Auto-reconnecting after disconnect...")
                                reconnectTrigger++
                            }
                        }
                    }
                }
                else -> {}
            }
        }
    }

    // Auto-reconnect when signaling reconnects after a network drop
    LaunchedEffect(Unit) {
        signalingClient.isConnectedFlow.collect { connected ->
            if (connected &&
                !isUserExited &&
                (connectionState is ViewerConnectionState.Disconnected ||
                    connectionState is ViewerConnectionState.Failed ||
                    connectionState is ViewerConnectionState.CameraTimeout)
            ) {
                AppLogger.i("ViewerMode", "Signaling restored, triggering camera reconnect")
                reconnectTrigger++
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { isControlsVisible = !isControlsVisible },
                    onDoubleTap = { isAspectFit = !isAspectFit }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        val containerWidth = maxWidth
        val containerHeight = maxHeight
        val aspect = videoAspectRatio ?: if (rotationDegrees.toInt() % 180 != 0) (9f / 16f) else (16f / 9f)
        val containerAspect = containerWidth / containerHeight

        val (viewWidth, viewHeight) = if (isAspectFit) {
            if (aspect > containerAspect) {
                Pair(containerWidth, containerWidth / aspect)
            } else {
                Pair(containerHeight * aspect, containerHeight)
            }
        } else {
            if (aspect > containerAspect) {
                Pair(containerHeight * aspect, containerHeight)
            } else {
                Pair(containerWidth, containerWidth / aspect)
            }
        }

        // Video Viewport with dynamic aspect-ratio and rotation support
        AndroidView(
            factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    init(webRtcManager.eglBase.eglBaseContext, object : RendererCommon.RendererEvents {
                        override fun onFirstFrameRendered() {
                            AppLogger.d("ViewerMode", "First remote frame rendered")
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                hasRenderedFirstFrame = true
                                if (connectionProgress.currentStep == ViewerConnectionStep.STARTING_VIDEO ||
                                    (targetCamera != null && webRtcManager.getPeerConnectionState(targetCamera.deviceId) == PeerConnection.PeerConnectionState.CONNECTED)
                                ) {
                                    completeConnectionToLive()
                                }
                            }
                        }

                        override fun onFrameResolutionChanged(vw: Int, vh: Int, rot: Int) {
                            AppLogger.i("ViewerMode", "Remote frame resolution changed: ${vw}x${vh}, rot=$rot")
                            val rw = if (rot == 90 || rot == 270) vh else vw
                            val rh = if (rot == 90 || rot == 270) vw else vh
                            if (rw > 0 && rh > 0) {
                                val newAspect = rw.toFloat() / rh.toFloat()
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    videoAspectRatio = newAspect
                                }
                            }
                        }
                    })
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    setEnableHardwareScaler(false)
                    surfaceRenderer = this
                    webRtcManager.setRemoteVideoRotation(rotationDegrees.toInt())
                    webRtcManager.attachRemoteRenderer(this)
                }
            },
            update = { renderer ->
                surfaceRenderer = renderer
                webRtcManager.setRemoteVideoRotation(rotationDegrees.toInt())
                webRtcManager.attachRemoteRenderer(renderer)
                renderer.setScalingType(
                    if (isAspectFit) RendererCommon.ScalingType.SCALE_ASPECT_FIT
                    else RendererCommon.ScalingType.SCALE_ASPECT_FILL
                )
            },
            onRelease = { renderer ->
                surfaceRenderer = null
                webRtcManager.detachRemoteRenderer(renderer)
                try {
                    renderer.release()
                } catch (e: Exception) {
                    AppLogger.w("ViewerModeScreen", "Error releasing SurfaceViewRenderer in onRelease: ${e.message}")
                }
            },
            modifier = Modifier.size(viewWidth, viewHeight)
        )

        // Pixel-aligned ActiveTrack bounding box overlay (intercepts box taps without hiding HUD)
        if (isActiveTrackOn) {
            ActiveTrackOverlay(
                state = activeTrackUiState,
                onOverlayTap = { nx, ny, slopX, slopY ->
                    activeTrackController.onOverlayTap(nx, ny, slopX, slopY)
                },
                onTapEmpty = { isControlsVisible = !isControlsVisible },
                onDoubleTapEmpty = { isAspectFit = !isAspectFit },
                modifier = Modifier.size(viewWidth, viewHeight)
            )
        }

        // Overlay Controls
        AnimatedVisibility(
            visible = isControlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Top Overlay
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.onSizeChanged { topHudHeightPx = it.height }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val backLabel = stringResource(R.string.exit_viewer_mode)
                        TooltipIconButton(label = backLabel) {
                            IconButton(onClick = {
                                exitViewer()
                            }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                            }
                        }

                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White
                            )
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .background(if (isLive) StatusLive else MaterialTheme.colorScheme.error, CircleShape)
                                )
                                Text(
                                    text = connectionStatus,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isLive) StatusLive else MaterialTheme.colorScheme.error
                                )
                                if (!isLive && !isConnecting) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    FilledTonalButton(
                                        onClick = { reconnectTrigger++ },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(20.dp)
                                    ) {
                                        Text(stringResource(R.string.action_retry), style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Videocam,
                                        contentDescription = stringResource(R.string.cd_camera_battery),
                                        modifier = Modifier.size(13.dp),
                                        tint = Color.LightGray
                                    )
                                    Text(
                                        text = stringResource(R.string.viewer_camera_battery_prefix, BatteryHelper.formatPercentage(paBatteryInfo)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = getBatteryColor(paBatteryInfo)
                                    )
                                }

                                Text(
                                    text = "•",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.Gray
                                )

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Smartphone,
                                        contentDescription = stringResource(R.string.cd_viewer_battery),
                                        modifier = Modifier.size(13.dp),
                                        tint = Color.LightGray
                                    )
                                    Text(
                                        text = stringResource(R.string.viewer_device_battery_prefix, BatteryHelper.formatPercentage(pbBatteryInfo)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = getBatteryColor(pbBatteryInfo)
                                    )
                                }
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Night Mode Toggle Button: Auto -> Night -> Normal -> Auto
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = when (nightModeSetting) {
                                    NightModeSetting.NIGHT -> MaterialTheme.colorScheme.primaryContainer
                                    NightModeSetting.AUTO -> if (isCameraNightActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer
                                    NightModeSetting.NORMAL -> MaterialTheme.colorScheme.surfaceContainer
                                },
                                modifier = Modifier.clickable {
                                    val nextSetting = when (nightModeSetting) {
                                        NightModeSetting.AUTO -> NightModeSetting.NIGHT
                                        NightModeSetting.NIGHT -> NightModeSetting.NORMAL
                                        NightModeSetting.NORMAL -> NightModeSetting.AUTO
                                    }
                                    nightModeSetting = nextSetting
                                    securityRepo.setNightModeSetting(nextSetting)
                                    targetCamera?.let { cam ->
                                        webRtcManager.sendDataChannelCommand(
                                            cam.deviceId,
                                            ControlCommand.SetNightMode(nextSetting.name)
                                        )
                                    }
                                    AppLogger.i("ViewerMode", "Toggled night mode to: $nextSetting")
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = when (nightModeSetting) {
                                            NightModeSetting.AUTO -> Icons.Default.BrightnessAuto
                                            NightModeSetting.NIGHT -> Icons.Default.Nightlight
                                            NightModeSetting.NORMAL -> Icons.Default.WbSunny
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = when (nightModeSetting) {
                                            NightModeSetting.NIGHT -> MaterialTheme.colorScheme.primary
                                            NightModeSetting.AUTO -> if (isCameraNightActive) MaterialTheme.colorScheme.primary else Color.White
                                            NightModeSetting.NORMAL -> Color.White
                                        }
                                    )
                                    Text(
                                        text = when (nightModeSetting) {
                                            NightModeSetting.AUTO -> stringResource(R.string.night_mode_auto)
                                            NightModeSetting.NIGHT -> stringResource(R.string.night_mode_night)
                                            NightModeSetting.NORMAL -> stringResource(R.string.night_mode_normal)
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = when (nightModeSetting) {
                                            NightModeSetting.NIGHT -> MaterialTheme.colorScheme.onPrimaryContainer
                                            NightModeSetting.AUTO -> if (isCameraNightActive) MaterialTheme.colorScheme.onPrimaryContainer else Color.White
                                            NightModeSetting.NORMAL -> Color.White
                                        }
                                    )
                                }
                            }

                            // Torch Button
                            val torchLabel = stringResource(R.string.cd_torch)
                            TooltipIconButton(label = torchLabel) {
                                IconButton(onClick = {
                                    if (targetCamera != null) {
                                        isTorchActive = !isTorchActive
                                        webRtcManager.sendDataChannelCommand(
                                            targetCamera.deviceId,
                                            ControlCommand.Torch(isTorchActive)
                                        )
                                    }
                                }) {
                                    Icon(
                                        imageVector = if (isTorchActive) Icons.Default.FlashOn else Icons.Default.FlashOff,
                                        contentDescription = torchLabel,
                                        tint = if (isTorchActive) MaterialTheme.colorScheme.primary else Color.White
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom Action Controls: 1 row when OM7 unavailable, 2 rows when OM7 available
                val rotateButton: @Composable () -> Unit = {
                    val label = stringResource(R.string.rotate_90)
                    TooltipIconButton(label = label, above = true) {
                        FilledTonalIconButton(
                            onClick = {
                                val newRotation = (rotationDegrees + 90f) % 360f
                                rotationDegrees = newRotation
                                videoAspectRatio?.let { currentAspect ->
                                    if (currentAspect > 0f) {
                                        videoAspectRatio = 1f / currentAspect
                                    }
                                }
                                webRtcManager.setRemoteVideoRotation(newRotation.toInt())
                                AppLogger.i("ViewerMode", "Rotate button clicked: new rotationDegrees=$newRotation")
                            }
                        ) {
                            Icon(Icons.Default.Rotate90DegreesCw, contentDescription = label)
                        }
                    }
                }
                val aspectButton: @Composable () -> Unit = {
                    val label = if (isAspectFit) stringResource(R.string.cd_fill_screen) else stringResource(R.string.cd_fit_screen)
                    TooltipIconButton(label = label, above = true) {
                        FilledTonalIconButton(
                            onClick = {
                                isAspectFit = !isAspectFit
                                AppLogger.i("ViewerMode", "Aspect Fit/Fill toggle clicked: isAspectFit=$isAspectFit")
                            }
                        ) {
                            Icon(
                                imageVector = if (isAspectFit) Icons.Default.Fullscreen else Icons.Default.FitScreen,
                                contentDescription = label
                            )
                        }
                    }
                }
                val audioButton: @Composable () -> Unit = {
                    val label = if (isAudioEnabled) stringResource(R.string.cd_audio_playback_on) else stringResource(R.string.cd_audio_playback_off)
                    TooltipIconButton(label = label, above = true) {
                        FilledTonalIconToggleButton(
                            checked = isAudioEnabled,
                            onCheckedChange = { enabled ->
                                isAudioEnabled = enabled
                                securityRepo.setViewerAudioPlaybackEnabled(enabled)
                                webRtcManager.setRemoteAudioEnabled(enabled)
                            }
                        ) {
                            Icon(
                                imageVector = if (isAudioEnabled) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                                contentDescription = label
                            )
                        }
                    }
                }
                val pttButton: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { heightDp ->
                    Surface(
                        shape = CircleShape,
                        color = if (isPttPressed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .height(heightDp)
                            .pointerInput(targetCamera?.deviceId) {
                                detectTapGestures(
                                    onPress = {
                                        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                                        if (!hasMic) {
                                            val hasRequested = prefs.getBoolean("has_requested_${Manifest.permission.RECORD_AUDIO}", false)
                                            if (!hasRequested) {
                                                prefs.edit { putBoolean("has_requested_${Manifest.permission.RECORD_AUDIO}", true) }
                                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                            } else {
                                                isMicPermanentlyDenied = checkIsMicPermanentlyDenied()
                                                showMicPermissionDialog = true
                                            }
                                            return@detectTapGestures
                                        }

                                        isPttPressed = true
                                        val wasAudioEnabled = isAudioEnabled
                                        if (wasAudioEnabled) {
                                            webRtcManager.setRemoteAudioEnabled(false)
                                        }
                                        webRtcManager.setPttActive(true)
                                        targetCamera?.let {
                                            webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.PttStart)
                                        }
                                        AppLogger.i("ViewerMode", "PTT pressed: transmitting voice")
                                        try {
                                            awaitRelease()
                                        } finally {
                                            isPttPressed = false
                                            webRtcManager.setPttActive(false)
                                            targetCamera?.let {
                                                webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.PttStop)
                                            }
                                            if (wasAudioEnabled) {
                                                webRtcManager.setRemoteAudioEnabled(true)
                                            }
                                            AppLogger.i("ViewerMode", "PTT released: audio stopped")
                                        }
                                    }
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 24.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = null)
                            Text(
                                text = if (isPttPressed) stringResource(R.string.viewer_ptt_transmitting) else stringResource(R.string.viewer_ptt_hold_to_talk),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }

                if (gimbalStatus.available) {
                    val isGimbalOnline = gimbalStatus.state == ControlCommand.GimbalStatus.STATE_CONNECTED
                    val canStartActiveTrack = isGimbalOnline && !gimbalStatus.asleep
                    val gimbalOfflineToastMsg = stringResource(R.string.gimbal_status_offline)
                    val gimbalAsleepToastMsg = stringResource(R.string.gimbal_status_asleep)

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            rotateButton()
                            aspectButton()

                            // Gimbal Control Toggle Button (disabled while ActiveTrack is ON)
                            val gimbalLabel = stringResource(R.string.gimbal_cd_toggle)
                            TooltipIconButton(label = gimbalLabel, above = true) {
                                FilledTonalIconToggleButton(
                                    checked = isGimbalPanelOpen,
                                    enabled = !isActiveTrackOn,
                                    onCheckedChange = { open ->
                                        isGimbalPanelOpen = open
                                        if (!open) {
                                            isGimbalDragging = false
                                            targetCamera?.let {
                                                webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalStop)
                                            }
                                        }
                                    },
                                    modifier = Modifier.alpha(
                                        when {
                                            isActiveTrackOn -> 0.35f
                                            isGimbalOnline -> 1f
                                            else -> 0.45f
                                        }
                                    )
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ControlCamera,
                                        contentDescription = gimbalLabel
                                    )
                                }
                            }

                            // ActiveTrack Toggle Button (disabled while manual Gimbal panel is open)
                            val activeTrackLabel = stringResource(R.string.active_track_cd_toggle)
                            TooltipIconButton(label = activeTrackLabel, above = true) {
                                FilledTonalIconToggleButton(
                                    checked = isActiveTrackOn,
                                    enabled = !isGimbalPanelOpen,
                                    onCheckedChange = { enable ->
                                        if (enable) {
                                            if (!isGimbalOnline) {
                                                Toast.makeText(
                                                    context,
                                                    gimbalOfflineToastMsg,
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } else if (gimbalStatus.asleep) {
                                                Toast.makeText(
                                                    context,
                                                    gimbalAsleepToastMsg,
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } else {
                                                isGimbalPanelOpen = false
                                                isGimbalDragging = false
                                                activeTrackController.turnOn(gimbalStatus)
                                            }
                                        } else {
                                            activeTrackController.turnOff(sendStop = true)
                                        }
                                    },
                                    modifier = Modifier.alpha(
                                        when {
                                            isGimbalPanelOpen -> 0.35f
                                            canStartActiveTrack -> 1f
                                            else -> 0.45f
                                        }
                                    )
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.CenterFocusStrong,
                                        contentDescription = activeTrackLabel
                                    )
                                }
                            }

                            audioButton()
                        }

                        // Row 2: centered Push-to-Talk Button
                        pttButton(if (containerWidth > containerHeight) 44.dp else 52.dp)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        rotateButton()
                        aspectButton()
                        pttButton(56.dp)
                        audioButton()
                    }
                }
            }
        }

        // Floating ActiveTrack Status Pill (stays visible when HUD auto-hides while ActiveTrack is ON)
        if (isActiveTrackOn) {
            val statusPillTopPadding = if (isControlsVisible) {
                val topHudDp = if (topHudHeightPx > 0) with(density) { topHudHeightPx.toDp() } else 96.dp
                16.dp + topHudDp + 8.dp
            } else {
                val compactBatDp = if (compactBatteryHeightPx > 0) with(density) { compactBatteryHeightPx.toDp() } else 28.dp
                12.dp + compactBatDp + 8.dp
            }
            ActiveTrackStatusPill(
                state = activeTrackUiState,
                onToggleFilter = {
                    val next = if (activeTrackUiState.classFilter == ActiveTrackClassFilter.SUBJECTS_ONLY) {
                        ActiveTrackClassFilter.ALL_OBJECTS
                    } else {
                        ActiveTrackClassFilter.SUBJECTS_ONLY
                    }
                    activeTrackController.setClassFilter(next)
                },
                onUntrack = { activeTrackController.untrackManual() },
                onClose = { activeTrackController.turnOff(sendStop = true) },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .safeDrawingPadding()
                    .padding(top = statusPillTopPadding, start = 16.dp, end = 16.dp)
            )
        }

        // Floating OM7 Gimbal Joystick Overlay (remains visible while open even when HUD auto-hides)
        if (isGimbalPanelOpen && gimbalStatus.available && !isActiveTrackOn) {
            val isLand = containerWidth > containerHeight
            val gimbalBottomPadding = when {
                !isControlsVisible -> if (isLand) 12.dp else 16.dp
                isLand -> 116.dp
                else -> 136.dp
            }
            GimbalOverlayCard(
                status = gimbalStatus,
                selectedSpeed = gimbalSpeedPreset,
                isLandscape = isLand,
                onSelectSpeed = { preset ->
                    gimbalSpeedPreset = preset
                    gimbalSpeedInitializedFromCamera = true
                    targetCamera?.let { cam ->
                        prefs.edit { putString("viewer_gimbal_speed_${cam.deviceId}", preset.name) }
                    }
                },
                onMove = { yaw, pitch ->
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(
                            it.deviceId,
                            ControlCommand.GimbalMove(yaw, pitch, gimbalSpeedPreset.name)
                        )
                    }
                },
                onStop = {
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalStop)
                    }
                },
                onRecenter = {
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalRecenter)
                    }
                },
                onSetHomeConfirmed = {
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalSetHome)
                    }
                },
                onGoHome = {
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalGoHome)
                    }
                },
                onCancelAutoOp = {
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalCancel)
                    }
                },
                onDragActiveChange = { active ->
                    isGimbalDragging = active
                },
                onClose = {
                    isGimbalPanelOpen = false
                    isGimbalDragging = false
                    targetCamera?.let {
                        webRtcManager.sendDataChannelCommand(it.deviceId, ControlCommand.GimbalStop)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .safeDrawingPadding()
                    .padding(end = if (isLand) 12.dp else 16.dp, bottom = gimbalBottomPadding)
            )
        }

        // Persistent compact battery badge when controls are auto-hidden
        if (!isControlsVisible) {
            Surface(
                color = Color.Black.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .safeDrawingPadding()
                    .padding(12.dp)
                    .onSizeChanged { compactBatteryHeightPx = it.height }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Videocam,
                            contentDescription = stringResource(R.string.cd_camera_battery),
                            modifier = Modifier.size(12.dp),
                            tint = Color.LightGray
                        )
                        Text(
                            text = BatteryHelper.formatPercentage(paBatteryInfo),
                            style = MaterialTheme.typography.labelSmall,
                            color = getBatteryColor(paBatteryInfo)
                        )
                    }

                    Text(
                        text = "•",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.Gray
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Smartphone,
                            contentDescription = stringResource(R.string.cd_viewer_battery),
                            modifier = Modifier.size(12.dp),
                            tint = Color.LightGray
                        )
                        Text(
                            text = BatteryHelper.formatPercentage(pbBatteryInfo),
                            style = MaterialTheme.typography.labelSmall,
                            color = getBatteryColor(pbBatteryInfo)
                        )
                    }
                }
            }
        }

        // Center 4-Step Live Connection Progress Card when Connecting
        if (isConnecting) {
            ViewerConnectionProgressCard(
                cameraName = displayName,
                progress = connectionProgress,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 360.dp)
            )
        }

        // Center Reconnect / Timeout Overlay when Disconnected, Failed, or CameraTimeout
        if (connectionState is ViewerConnectionState.Disconnected ||
            connectionState is ViewerConnectionState.Failed ||
            connectionState is ViewerConnectionState.CameraTimeout
        ) {
            val isTimeout = connectionState is ViewerConnectionState.CameraTimeout
            Surface(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp)
                    .widthIn(max = 360.dp),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = if (isTimeout) Icons.Default.TimerOff else Icons.Default.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = connectionStatus,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (isTimeout) stringResource(R.string.viewer_camera_timeout_desc)
                        else stringResource(R.string.viewer_reconnect_prompt),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.LightGray,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = {
                            if (isTimeout) {
                                val altBroker = MqttSignalingClient.alternateBrokerHost(signalingClient.activeBrokerHostFlow.value)
                                if (altBroker != null) {
                                    preferredBrokerOverride = altBroker
                                    AppLogger.i("ViewerMode", "Manual reconnect after CameraTimeout switching to alternate broker: $altBroker")
                                }
                            }
                            reconnectTrigger++
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.viewer_reconnect_now))
                    }
                }
            }
        }

        // Symmetric NAT / Android 17 Local Network Permission Error Dialog
        if (hasSymmetricNatError) {
            val isLocalNetworkPermissionDenied = Build.VERSION.SDK_INT >= 37 &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_LOCAL_NETWORK
                ) != PackageManager.PERMISSION_GRANTED
            AlertDialog(
                onDismissRequest = { hasSymmetricNatError = false },
                title = { Text(stringResource(R.string.viewer_status_connection_failed)) },
                text = {
                    Text(
                        if (isLocalNetworkPermissionDenied) {
                            stringResource(R.string.viewer_local_network_denied_desc)
                        } else {
                            stringResource(R.string.viewer_symmetric_nat_desc)
                        }
                    )
                },
                confirmButton = {
                    if (isLocalNetworkPermissionDenied) {
                        TextButton(onClick = {
                            hasSymmetricNatError = false
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(intent)
                        }) {
                            Text(stringResource(R.string.permission_open_settings))
                        }
                    } else {
                        TextButton(onClick = {
                            hasSymmetricNatError = false
                            exitViewer()
                        }) {
                            Text(stringResource(R.string.action_exit))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        hasSymmetricNatError = false
                        reconnectTrigger++
                    }) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            )
        }

        if (showMicPermissionDialog) {
            AlertDialog(
                onDismissRequest = { showMicPermissionDialog = false },
                title = { Text(stringResource(R.string.permission_dialog_title)) },
                text = { Text(stringResource(R.string.permission_audio_reason)) },
                confirmButton = {
                    Button(
                        onClick = {
                            if (isMicPermanentlyDenied) {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
                                context.startActivity(intent)
                            } else {
                                prefs.edit { putBoolean("has_requested_${Manifest.permission.RECORD_AUDIO}", true) }
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    ) {
                        Text(
                            if (isMicPermanentlyDenied) stringResource(R.string.permission_open_settings)
                            else stringResource(R.string.permission_grant)
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showMicPermissionDialog = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    }

    DisposableEffect(Unit) {
        AudioRoutingManager.routeToSpeaker(context, adjustVolume = isAudioEnabled)
        onDispose {
            if (!isUserExited) {
                cleanupViewerResources()
            } else {
                webRtcManager.stopViewerAudioCapture()
                AudioRoutingManager.restoreNormalMode(context)
            }
            surfaceRenderer?.let { renderer ->
                surfaceRenderer = null
                webRtcManager.detachRemoteRenderer(renderer)
                try {
                    renderer.release()
                } catch (e: Exception) {
                    AppLogger.w("ViewerModeScreen", "Error releasing SurfaceViewRenderer in onRelease: ${e.message}")
                }
            }
        }
    }
}

@Composable
private fun ViewerConnectionProgressCard(
    cameraName: String,
    progress: ViewerConnectionProgress,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.viewer_connecting_to_title, cameraName),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                progress.typicalConnectMs?.let { typicalMs ->
                    Text(
                        text = stringResource(
                            R.string.viewer_usually_connects_in,
                            ViewerConnectionProgress.formatDurationSec(typicalMs)
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.LightGray,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            ViewerConnectionStep.entries.forEach { step ->
                val isCompleted = progress.isStepCompleted(step)
                val isActive = progress.isStepActive(step)
                val durationMs = progress.stepDurationMs(step)

                val stepText = when (step) {
                    ViewerConnectionStep.CONNECTING_NETWORK -> when {
                        isCompleted -> stringResource(R.string.viewer_step_network_done)
                        else -> stringResource(R.string.viewer_step_network_active)
                    }
                    ViewerConnectionStep.REACHING_CAMERA -> when {
                        isCompleted -> stringResource(R.string.viewer_step_camera_done)
                        isActive && progress.isCameraWakingUp -> stringResource(R.string.viewer_step_camera_waking)
                        isActive -> stringResource(R.string.viewer_step_camera_active)
                        else -> stringResource(R.string.viewer_step_camera_pending)
                    }
                    ViewerConnectionStep.ESTABLISHING_LINK -> when {
                        isCompleted -> stringResource(R.string.viewer_step_link_done)
                        isActive -> stringResource(R.string.viewer_step_link_active)
                        else -> stringResource(R.string.viewer_step_link_pending)
                    }
                    ViewerConnectionStep.STARTING_VIDEO -> when {
                        isCompleted -> stringResource(R.string.viewer_step_video_done)
                        isActive -> stringResource(R.string.viewer_step_video_active)
                        else -> stringResource(R.string.viewer_step_video_pending)
                    }
                }

                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier.size(20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                isCompleted -> Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = StatusLive,
                                    modifier = Modifier.size(18.dp)
                                )
                                isActive -> CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                else -> Icon(
                                    imageVector = Icons.Default.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = Color.Gray.copy(alpha = 0.55f),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }

                        Text(
                            text = stepText,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                            color = when {
                                isCompleted -> Color.White.copy(alpha = 0.9f)
                                isActive -> Color.White
                                else -> Color.Gray
                            },
                            modifier = Modifier.weight(1f)
                        )

                        if (isCompleted && durationMs != null) {
                            Text(
                                text = stringResource(
                                    R.string.viewer_step_duration_sec,
                                    ViewerConnectionProgress.formatDurationSec(durationMs)
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = StatusLive
                            )
                        }
                    }

                    if (step == ViewerConnectionStep.REACHING_CAMERA && progress.shouldShowCountdown()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 30.dp, top = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.viewer_reaching_attempt_countdown,
                                    progress.attempt,
                                    progress.maxAttempts,
                                    progress.remainingTimeoutSec
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            LinearProgressIndicator(
                                progress = { progress.timeoutProgressFraction() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp),
                                color = MaterialTheme.colorScheme.primary,
                                trackColor = Color.DarkGray
                            )
                            if (progress.shouldShowSlowHint()) {
                                Text(
                                    text = stringResource(R.string.viewer_reaching_slow_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.LightGray
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun getBatteryColor(info: BatteryInfo?): Color {
    return if (info != null && info.percentage in 0..15 && !info.isCharging) {
        Color(0xFFFF6E6E)
    } else {
        Color.White
    }
}
