package com.a0soft.gphone.camonitor.ui.pairing

import android.content.Context
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.a0soft.gphone.camonitor.CamMonitorApp
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.PairingParseResult
import com.a0soft.gphone.camonitor.data.model.PairingPayload
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.SecurityRepository
import com.a0soft.gphone.camonitor.data.signaling.SignalingClient
import com.a0soft.gphone.camonitor.log.AppLogger
import com.a0soft.gphone.camonitor.service.CameraMonitorService
import com.a0soft.gphone.camonitor.ui.home.sanitizeDeviceName
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerPairingScreen(
    onPairingSuccess: (String) -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    val app = remember { CamMonitorApp.instance }
    val securityRepo = app.securityRepository
    val signalingClient = app.signalingClient

    var isScanning by remember { mutableStateOf(true) }
    var isPairingSuccessful by remember { mutableStateOf(false) }
    val defaultPairingStatus = stringResource(R.string.viewer_pairing_align_qr)
    var pairingStatus by remember { mutableStateOf<String?>(null) }
    var cameraControl by remember { mutableStateOf<androidx.camera.core.CameraControl?>(null) }
    var isTorchEnabled by remember { mutableStateOf(false) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var analyzerExecutor by remember { mutableStateOf<java.util.concurrent.ExecutorService?>(null) }
    var isDisposed by remember { mutableStateOf(false) }

    BackHandler {
        onCancel()
    }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed = true
            securityRepo.clearPairingContext()
            val keepConnected = isPairingSuccessful || CameraMonitorService.isRunning
            if (keepConnected) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        signalingClient.refreshSubscriptions()
                    } catch (_: Exception) {}
                }
            } else {
                signalingClient.stopListeningAsync()
            }
            try {
                cameraControl?.enableTorch(false)
                cameraProviderRef?.unbindAll()
                analyzerExecutor?.shutdown()
            } catch (e: Exception) {
                AppLogger.e("ViewerPairing", "Error unbinding CameraX on dispose", e)
            }
            try {
                val future = ProcessCameraProvider.getInstance(context)
                if (future.isDone) {
                    future.get().unbindAll()
                } else {
                    future.addListener({
                        try {
                            future.get().unbindAll()
                        } catch (_: Exception) {}
                    }, ContextCompat.getMainExecutor(context))
                }
            } catch (_: Exception) {}
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.viewer_pairing_title)) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    IconButton(onClick = {
                        isTorchEnabled = !isTorchEnabled
                        cameraControl?.enableTorch(isTorchEnabled)
                    }) {
                        Icon(Icons.Default.FlashOn, contentDescription = stringResource(R.string.cd_torch))
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // CameraX Viewfinder
            AndroidView(
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }

                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    cameraProviderFuture.addListener({
                        if (isDisposed) return@addListener
                        val cameraProvider = cameraProviderFuture.get()
                        if (isDisposed) return@addListener
                        cameraProviderRef = cameraProvider
                        val preview = Preview.Builder().build().also {
                            it.surfaceProvider = previewView.surfaceProvider
                        }

                        val imageAnalysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()

                        val executor = Executors.newSingleThreadExecutor()
                        analyzerExecutor = executor
                        val reader = MultiFormatReader()

                        imageAnalysis.setAnalyzer(executor) { imageProxy ->
                            if (!isScanning) {
                                imageProxy.close()
                                return@setAnalyzer
                            }

                            val result = scanQrFromImageProxy(imageProxy, reader)
                            imageProxy.close()

                            if (result != null) {
                                isScanning = false
                                coroutineScope.launch {
                                    handleScannedQr(
                                        context,
                                        result,
                                        securityRepo,
                                        signalingClient,
                                        onSuccess = { pairedCamId ->
                                            isPairingSuccessful = true
                                            try {
                                                cameraControl?.enableTorch(false)
                                                cameraProvider.unbindAll()
                                                executor.shutdown()
                                            } catch (_: Exception) {}
                                            onPairingSuccess(pairedCamId)
                                        },
                                        onRetry = { isScanning = true }
                                    ) { status ->
                                        pairingStatus = status
                                    }
                                }
                            }
                        }

                        try {
                            cameraProvider.unbindAll()
                            val cam = cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                imageAnalysis
                            )
                            cameraControl = cam.cameraControl
                        } catch (e: Exception) {
                            AppLogger.e("ViewerPairing", "CameraX binding failed", e)
                        }
                    }, ContextCompat.getMainExecutor(ctx))

                    previewView
                },
                onRelease = {
                    isDisposed = true
                    try {
                        cameraControl?.enableTorch(false)
                        cameraProviderRef?.unbindAll()
                        analyzerExecutor?.shutdown()
                    } catch (_: Exception) {}
                },
                modifier = Modifier.fillMaxSize()
            )

            // Scanning Reticle Overlay
            Canvas(modifier = Modifier.fillMaxSize()) {
                val boxSize = 260.dp.toPx()
                val left = (size.width - boxSize) / 2
                val top = (size.height - boxSize) / 2

                val backgroundPath = Path().apply {
                    addRect(Rect(0f, 0f, size.width, size.height))
                }
                val cutoutPath = Path().apply {
                    addRoundRect(
                        RoundRect(
                            rect = Rect(left, top, left + boxSize, top + boxSize),
                            cornerRadius = CornerRadius(24.dp.toPx())
                        )
                    )
                }

                val overlayPath = Path.combine(
                    operation = androidx.compose.ui.graphics.PathOperation.Difference,
                    path1 = backgroundPath,
                    path2 = cutoutPath
                )
                drawPath(overlayPath, Color.Black.copy(alpha = 0.6f))
            }

            // Bottom Prompt
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(24.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.9f)
            ) {
                Text(
                    text = pairingStatus ?: defaultPairingStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

private fun scanQrFromImageProxy(image: ImageProxy, reader: MultiFormatReader): String? {
    val plane = image.planes[0]
    val buffer: ByteBuffer = plane.buffer
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)

    val width = image.width
    val height = image.height
    val source = PlanarYUVLuminanceSource(bytes, width, height, 0, 0, width, height, false)
    val binaryBitmap = BinaryBitmap(HybridBinarizer(source))

    return try {
        val result = reader.decodeWithState(binaryBitmap)
        result.text
    } catch (_: Exception) {
        null
    }
}

private suspend fun handleScannedQr(
    context: Context,
    qrText: String,
    securityRepo: SecurityRepository,
    signalingClient: SignalingClient,
    onSuccess: (String) -> Unit,
    onRetry: () -> Unit,
    updateStatus: (String) -> Unit
) {
    val payload = when (val parsed = PairingPayload.parseQrContent(qrText)) {
        is PairingParseResult.Success -> parsed.payload
        is PairingParseResult.VersionMismatch -> {
            AppLogger.w("ViewerPairing", "Rejected incompatible QR version: v${parsed.foundVersion}")
            updateStatus(context.getString(R.string.viewer_pairing_version_mismatch))
            delay(2500.milliseconds)
            onRetry()
            return
        }
        PairingParseResult.Invalid -> {
            updateStatus(context.getString(R.string.viewer_pairing_invalid_qr))
            delay(2.seconds)
            onRetry()
            return
        }
    }

    // Pre-check camera slot limit before consuming PA's OTP slot
    val preExisting = securityRepo.getPairedDevice(payload.deviceId, PairedDevice.ROLE_CAMERA)
    if (preExisting == null && securityRepo.getPairedCameras().size >= SecurityRepository.MAX_PAIRED_CAMERAS) {
        updateStatus(context.getString(R.string.viewer_pairing_limit_reached, SecurityRepository.MAX_PAIRED_CAMERAS))
        delay(2500.milliseconds)
        onRetry()
        return
    }

    // Arm strict v2 viewer pairing context (locks PA deviceId + pkHash + PAIR_CONFIRM-only topic)
    securityRepo.setActiveViewerPairingContext(
        otp = payload.secret,
        expectedPaDeviceId = payload.deviceId,
        expectedPaPkHash = payload.pkHash
    )

    updateStatus(context.getString(R.string.viewer_pairing_connecting_broker))

    val connected = signalingClient.startListening(preferredBrokerHost = payload.broker)
    if (!connected) {
        updateStatus(context.getString(R.string.viewer_pairing_broker_failed))
    } else {
        signalingClient.refreshSubscriptions()
        updateStatus(context.getString(R.string.viewer_pairing_authenticating, payload.name))
    }

    val request = SignalingMessage.PairRequest(
        pbDeviceId = securityRepo.getDeviceId(),
        pbName = securityRepo.getDeviceName(),
        pbPublicKeyBase64 = securityRepo.getDevicePublicKeyBase64()
    )

    var showedAuthenticating = connected
    var isFinished = false

    val outcome = withTimeoutOrNull(20.seconds) {
        val result = CompletableDeferred<Pair<Boolean, String?>>()
        val retryJob = launch(Dispatchers.IO) {
            var attempts = 0
            while (isActive && !result.isCompleted && attempts < 15) {
                attempts++
                AppLogger.i("ViewerPairing", "Sending v2 PAIR_REQUEST to ${payload.deviceId} (Attempt #$attempts)")
                val sent = signalingClient.sendPairRequest(payload.deviceId, payload.secret, request)
                if (sent && !showedAuthenticating) {
                    showedAuthenticating = true
                    updateStatus(context.getString(R.string.viewer_pairing_authenticating, payload.name))
                }
                delay(1200.milliseconds)
            }
        }

        val collectJob = launch {
            signalingClient.incomingMessages.collect { (senderId, msg) ->
                if (msg is SignalingMessage.PairConfirm && senderId == payload.deviceId) {
                    if (senderId != msg.paDeviceId) {
                        AppLogger.w("ViewerPairing", "Dropped PAIR_CONFIRM: senderId mismatch ($senderId != ${msg.paDeviceId})")
                        return@collect
                    }

                    // Enforce Public Key Immutability Guard BEFORE marking confirmed or cancelling silently
                    val existing = securityRepo.getPairedDevice(msg.paDeviceId, PairedDevice.ROLE_CAMERA)
                    if (existing != null && existing.publicKeyBase64 != msg.paPublicKeyBase64) {
                        AppLogger.w("ViewerPairing", "PairConfirm rejected: deviceId ${msg.paDeviceId} already bound to a different public key")
                        securityRepo.clearPairingContext()
                        result.complete(false to context.getString(R.string.viewer_pairing_pubkey_mismatch))
                        return@collect
                    }

                    securityRepo.clearPairingContext()
                    val sanitizedName = sanitizeDeviceName(msg.paName).ifEmpty { "Camera" }
                    val pairedCam = PairedDevice(
                        deviceId = msg.paDeviceId,
                        name = sanitizedName,
                        publicKeyBase64 = msg.paPublicKeyBase64,
                        pairedTimestamp = existing?.pairedTimestamp ?: System.currentTimeMillis(),
                        role = PairedDevice.ROLE_CAMERA,
                        broker = signalingClient.activeBrokerHostFlow.value
                    )
                    val added = securityRepo.addPairedDevice(pairedCam, maxLimit = SecurityRepository.MAX_PAIRED_CAMERAS)
                    if (added) {
                        signalingClient.refreshSubscriptions()
                        result.complete(true to msg.paDeviceId)
                    } else {
                        AppLogger.w("ViewerPairing", "Failed to add paired camera: maximum limit of ${SecurityRepository.MAX_PAIRED_CAMERAS} reached")
                        result.complete(
                            false to context.getString(
                                R.string.viewer_pairing_limit_reached,
                                SecurityRepository.MAX_PAIRED_CAMERAS
                            )
                        )
                    }
                }
            }
        }

        try {
            result.await()
        } finally {
            retryJob.cancel()
            collectJob.cancel()
        }
    }

    if (outcome != null) {
        isFinished = true
        val (ok, detail) = outcome
        if (ok && detail != null) {
            updateStatus(context.getString(R.string.viewer_pairing_success))
            delay(300.milliseconds)
            onSuccess(detail)
            return
        } else {
            updateStatus(detail ?: context.getString(R.string.viewer_pairing_timeout))
            delay(2500.milliseconds)
            if (CameraMonitorService.isRunning) {
                signalingClient.refreshSubscriptions()
            } else {
                signalingClient.stopListeningAsync()
            }
            onRetry()
            return
        }
    }

    if (!isFinished) {
        AppLogger.w("ViewerPairing", "Pairing timed out with ${payload.name}")
        securityRepo.clearPairingContext()
        updateStatus(context.getString(R.string.viewer_pairing_timeout))
        delay(2500L.milliseconds)
        if (CameraMonitorService.isRunning) {
            signalingClient.refreshSubscriptions()
        } else {
            signalingClient.stopListeningAsync()
        }
        onRetry()
    }
}
