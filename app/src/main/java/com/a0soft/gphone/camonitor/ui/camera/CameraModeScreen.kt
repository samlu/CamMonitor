package com.a0soft.gphone.camonitor.ui.camera

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.ServiceConnection
import android.os.IBinder
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import com.a0soft.gphone.camonitor.config.AppConfig
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.log.AppLogger
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.a0soft.gphone.camonitor.CamMonitorApp
import com.a0soft.gphone.camonitor.data.security.SecurityRepository
import com.a0soft.gphone.camonitor.service.CameraMonitorService
import com.a0soft.gphone.camonitor.service.CameraStreamingState
import com.a0soft.gphone.camonitor.ui.home.sanitizeDeviceName
import com.a0soft.gphone.camonitor.ui.theme.StatusLive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

@Composable
fun CameraModeScreen(
    initialLocked: Boolean = false,
    onExitCameraMode: () -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val activity = context as? Activity
    val view = LocalView.current
    val window = activity?.window

    val app = remember { CamMonitorApp.instance }
    val securityRepo = app.securityRepository

    var service by remember { mutableStateOf<CameraMonitorService?>(null) }
    var streamingState by remember { mutableStateOf(CameraStreamingState.IDLE) }
    var isPttReceiving by remember { mutableStateOf(false) }
    var isCameraEnabled by rememberSaveable { mutableStateOf(false) }
    var isLowDataMode by rememberSaveable { mutableStateOf(false) }
    var isFrontCamera by rememberSaveable { mutableStateOf(false) }
    val activeViewers by app.webRtcManager.activeViewersCount.collectAsState()
    var pairedViewersCount by remember { mutableIntStateOf(securityRepo.getPairedViewers().size) }
    val isTorchOn by app.torchManager.isTorchOn.collectAsState()
    val isNightModeActive by app.webRtcManager.isNightModeActive.collectAsState()
    val streamFps by app.webRtcManager.streamFps.collectAsState()

    LifecycleResumeEffect(Unit) {
        pairedViewersCount = securityRepo.getPairedViewers().size
        onPauseOrDispose {}
    }

    // Locked = "black screen" + touch guard. Entering it is the ONLY way to turn
    // the display off, and every entry point goes through enterLocked() so the
    // manual button and the 60s idle timer can never diverge.
    var isLocked by rememberSaveable { mutableStateOf(initialLocked) }
    var idleSeconds by remember { mutableIntStateOf(0) }
    var cameraName by remember { mutableStateOf(securityRepo.getDeviceName()) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var localSurfaceRenderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }

    // Gesture gate: ignore anything that happens in the first 300ms after locking
    // (the click that locked the screen, or a fast double tap).
    var lockArmedAt by remember { mutableLongStateOf(if (initialLocked) android.os.SystemClock.elapsedRealtime() else 0L) }
    var unlockHintTick by remember { mutableIntStateOf(0) }
    val showUnlockHint = unlockHintTick > 0

    fun enterLocked() {
        if (!isLocked) {
            AppLogger.i("CameraModeScreen", "Entering locked black screen (touch guard on)")
        }
        isLocked = true
        idleSeconds = 0
        // A dialog is a separate window: it would float on top of the black
        // screen and its outside-tap dismissal would silently bypass the lock.
        showRenameDialog = false
        lockArmedAt = android.os.SystemClock.elapsedRealtime()
        unlockHintTick++
    }

    fun unlockFromGesture() {
        isLocked = false
        idleSeconds = 0
        unlockHintTick = 0
        AppLogger.i("CameraModeScreen", "Unlocked by swipe")
    }

    // The hint must fade out on its own: on an AMOLED panel a permanently drawn
    // hint would be a static bright element on an otherwise black screen.
    // Keying on unlockHintTick restarts the full 1.5s fade-out timer on every tap.
    LaunchedEffect(unlockHintTick) {
        if (unlockHintTick > 0) {
            delay(BlackScreenUnlockPolicy.HINT_DELAY_MS)
            unlockHintTick = 0
        }
    }

    BackHandler {
        when {
            showRenameDialog -> showRenameDialog = false
            // Consume back while locked: a stray back press in a pocket would
            // otherwise drop the camera out of streaming mode entirely.
            isLocked -> AppLogger.d("CameraModeScreen", "Back press ignored while locked")
            else -> {
                val stopIntent = Intent(context, CameraMonitorService::class.java)
                context.stopService(stopIntent)
                onExitCameraMode()
            }
        }
    }

    // Bind CameraMonitorService
    DisposableEffect(Unit) {
        val serviceIntent = Intent(context, CameraMonitorService::class.java)
        context.startForegroundService(serviceIntent)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val localBinder = binder as? CameraMonitorService.LocalBinder
                val s = localBinder?.getService()
                service = s
                isCameraEnabled = s?.isCameraEnabled ?: false
                s?.startStreaming()
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                service = null
            }
        }
        context.bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        onDispose {
            context.unbindService(connection)
            localSurfaceRenderer?.let { renderer ->
                localSurfaceRenderer = null
                app.webRtcManager.detachLocalRenderer(renderer)
                try {
                    renderer.release()
                } catch (e: Exception) {
                    AppLogger.w("CameraModeScreen", "Error releasing SurfaceViewRenderer in onDispose: ${e.message}")
                }
            }
        }
    }

    // Observe service streaming state and PTT intercom state
    LaunchedEffect(service) {
        val s = service ?: return@LaunchedEffect
        launch {
            s.streamingState.collect { state ->
                streamingState = state
            }
        }
        launch {
            s.isPttReceiving.collect { receiving ->
                isPttReceiving = receiving
            }
        }
    }

    // =========================================================================
    // POWER ARCHITECTURE GOTCHA (Fix 1):
    // DO NOT hold FLAG_KEEP_SCREEN_ON 24/7 during locked black screen!
    //
    // Common Developer Mistake:
    // In PR #6, developers assumed that an AMOLED screen displaying pure black (#000000)
    // at 0.01 brightness consumes virtually zero power, so FLAG_KEEP_SCREEN_ON was held
    // continuously for the entire streaming session to "prevent sleep".
    //
    // The Cost:
    // On modern Android hardware, holding FLAG_KEEP_SCREEN_ON forces PowerManagerService
    // to maintain `mHoldingDisplaySuspendBlocker = true`. Even with black pixels, the
    // hardware display panel, display controller, and SurfaceFlinger remain fully powered,
    // consuming ~180-240mA continuously (2451 mAh drain overnight) and preventing the
    // SoC from entering deep suspend (Doze).
    //
    // The Resolution:
    // Keep the display awake ONLY while unlocked (!isLocked) so the live preview doesn't
    // sleep while a user is actively monitoring.
    // When locked (isLocked == true), release FLAG_KEEP_SCREEN_ON so the display hardware
    // powers off and the SoC enters deep suspend while CameraMonitorService sustains
    // background signaling via PARTIAL_WAKE_LOCK.
    //
    // NOTE: The Touch Guard (preventing stray touches) is handled by BlackScreenUnlockPolicy
    // and pointerInput; it does NOT depend on FLAG_KEEP_SCREEN_ON. If the screen is woken
    // (via tap-to-wake or power button), isLocked remains true and stray taps are swallowed.
    // =========================================================================
    DisposableEffect(window, isLocked) {
        if (window != null) {
            if (BlackScreenUnlockPolicy.shouldKeepScreenOn(isLocked)) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                AppLogger.i("CameraModeScreen", "Screen keep-on active (unlocked)")
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                AppLogger.i("CameraModeScreen", "Screen keep-on released (locked black screen)")
            }
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            AppLogger.i("CameraModeScreen", "Screen keep-on released")
        }
    }

    // Idle timer: 60s without a touch while active locks the display.
    // Keyed on isServiceActive (not raw streamingState) so background transitions
    // between WAITING_FOR_VIEWERS, STREAMING, and PAUSED_INACTIVITY do not reset
    // the 60s touch-idle countdown.
    val isServiceActive = streamingState != CameraStreamingState.IDLE
    LaunchedEffect(isLocked, showRenameDialog, isServiceActive) {
        if (!isLocked && !showRenameDialog && isServiceActive) {
            idleSeconds = 0
            while (idleSeconds < AppConfig.OLED_AUTO_LOCK_SEC) {
                delay(1000L)
                idleSeconds++
            }
            enterLocked()
        }
    }

    // Brightness + immersive mode follow the lock state.
    DisposableEffect(isLocked) {
        if (window != null) {
            val insetsController = WindowCompat.getInsetsController(window, view)
            val params = window.attributes
            if (isLocked) {
                params.screenBrightness = BlackScreenUnlockPolicy.LOCKED_BRIGHTNESS
                window.attributes = params
                insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                insetsController.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = params
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (window != null) {
                val params = window.attributes
                params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = params
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // Best-effort re-arm of the touch guard when the window regains focus.
    //
    // Pulling the notification shade (or any overlay) takes focus away and can
    // leave the system bars visible on top of the locked screen. We cannot forbid
    // the shade without device-owner rights, but we can put the bars back.
    val lockedSnapshot by rememberUpdatedState(isLocked)
    DisposableEffect(window, view) {
        if (window == null) return@DisposableEffect onDispose {}
        val observer = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && lockedSnapshot) {
                view.postDelayed({
                    if (lockedSnapshot) {
                        WindowCompat.getInsetsController(window, view)
                            .hide(WindowInsetsCompat.Type.systemBars())
                    }
                }, 250L)
            }
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(observer)
        onDispose {
            runCatching { view.viewTreeObserver.removeOnWindowFocusChangeListener(observer) }
        }
    }

    // Root UI Container
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(isLocked) {
                if (!isLocked) {
                    // Observe presses in the INITIAL pass and never consume them:
                    // HUD buttons keep working, but any touch still resets the 60s
                    // idle timer (a child button would otherwise swallow the tap
                    // and the screen could lock while the user is still tapping).
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            if (event.changes.any { it.pressed && !it.previousPressed }) {
                                idleSeconds = 0
                            }
                        }
                    }
                } else {
                    // Swipe-to-unlock. A tap only reveals the hint: on an AMOLED
                    // the screen is genuinely black, so a permanently drawn track
                    // would be invisible AND would burn in.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        unlockHintTick++
                        // Threshold and accept/reject rule live in BlackScreenUnlockPolicy
                        // so they can be unit-tested without a Compose test runner.
                        // A zero-width first layout must not turn any touch into an unlock.
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull() ?: break
                            change.consume()
                            val dx = change.position.x - down.position.x
                            val dy = change.position.y - down.position.y
                            val sinceLockMs = android.os.SystemClock.elapsedRealtime() - lockArmedAt
                            if (BlackScreenUnlockPolicy.shouldUnlock(dx, dy, size.width.toFloat(), sinceLockMs)) {
                                unlockFromGesture()
                                break
                            }
                            if (!change.pressed) break
                        }
                    }
                }
            }
    ) {
        val isLandscape = (maxWidth > maxHeight) ||
            (configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)

        // Local Camera Live Viewfinder
        if (!isLocked && isCameraEnabled && streamingState != CameraStreamingState.PAUSED_INACTIVITY) {
            AndroidView(
                factory = { ctx ->
                    SurfaceViewRenderer(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        init(app.webRtcManager.eglBase.eglBaseContext, null)
                        setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                        setEnableHardwareScaler(false)
                        localSurfaceRenderer = this
                        app.webRtcManager.attachLocalRenderer(this)
                    }
                },
                update = { renderer ->
                    localSurfaceRenderer = renderer
                    app.webRtcManager.attachLocalRenderer(renderer)
                },
                onRelease = { renderer ->
                    localSurfaceRenderer = null
                    app.webRtcManager.detachLocalRenderer(renderer)
                    try {
                        renderer.release()
                    } catch (e: Exception) {
                        AppLogger.w("CameraModeScreen", "Error releasing SurfaceViewRenderer in onRelease: ${e.message}")
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }

        if (!isLocked && !isCameraEnabled) {
            Column(
                modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("Kamera kapalı", color = Color.White, style = MaterialTheme.typography.headlineMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text("Mikrofon hazır; uzaktan dinleme için bağlantı bekleniyor. Görüntü aktarımı başlamaz.", color = Color.LightGray)
            }
        }

        if (!isLocked && isCameraEnabled && streamingState == CameraStreamingState.PAUSED_INACTIVITY) {
            // Standby View after 15s of 0 viewers
            CameraPausedStandbyView(
                activeViewers = activeViewers,
                pairedViewers = pairedViewersCount,
                onResume = {
                    idleSeconds = 0
                    service?.resumeStreamingFromPause()
                },
                onExit = {
                    val stopIntent = Intent(context, CameraMonitorService::class.java)
                    context.stopService(stopIntent)
                    onExitCameraMode()
                }
            )
        } else if (!isLocked) {
            // Active Streaming HUD
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Top HUD Bar
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Pulsing Live Indicator
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .background(StatusLive, CircleShape)
                            )
                            Text(
                                text = stringResource(R.string.camera_live_badge, streamFps),
                                style = MaterialTheme.typography.labelLarge,
                                color = StatusLive
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Active Viewers (Concurrent Streams)
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainer
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Visibility,
                                        contentDescription = stringResource(R.string.cd_active_viewers),
                                        tint = if (activeViewers > 0) StatusLive else LocalContentColor.current,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    val activeText = if (isLandscape) {
                                        stringResource(
                                            R.string.camera_viewers_count,
                                            activeViewers,
                                            SecurityRepository.MAX_CONCURRENT_VIEWERS
                                        )
                                    } else {
                                        stringResource(
                                            R.string.camera_viewers_count_short,
                                            activeViewers,
                                            SecurityRepository.MAX_CONCURRENT_VIEWERS
                                        )
                                    }
                                    Text(activeText, style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            // Paired Viewers Count
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainer
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Group,
                                        contentDescription = stringResource(R.string.cd_paired_viewers),
                                        modifier = Modifier.size(16.dp)
                                    )
                                    val pairedText = if (isLandscape) {
                                        stringResource(
                                            R.string.camera_paired_viewers_count,
                                            pairedViewersCount,
                                            SecurityRepository.MAX_PAIRED_VIEWERS
                                        )
                                    } else {
                                        stringResource(
                                            R.string.camera_viewers_count_short,
                                            pairedViewersCount,
                                            SecurityRepository.MAX_PAIRED_VIEWERS
                                        )
                                    }
                                    Text(pairedText, style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            // Night mode badge
                            if (isNightModeActive) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Nightlight,
                                            contentDescription = stringResource(R.string.camera_night_mode_active),
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            stringResource(R.string.camera_night_mode_active),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                }
                            }

                            // Torch status
                            Icon(
                                imageVector = if (isTorchOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                                contentDescription = null,
                                tint = if (isTorchOn) MaterialTheme.colorScheme.primary else Color.Gray,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                // Middle Info
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AnimatedVisibility(
                        visible = isPttReceiving,
                        enter = fadeIn(),
                        exit = fadeOut()
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(bottom = 12.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = Color.White)
                                Text(
                                    text = stringResource(R.string.camera_intercom_live),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = Color.White
                                )
                            }
                        }
                    }

                    Text(
                        text = cameraName,
                        style = MaterialTheme.typography.headlineSmall,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(onClick = { showRenameDialog = true }) {
                        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.dialog_rename_camera_title))
                    }
                }

                // Explicit camera and bandwidth controls
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = {
                                val next = !isCameraEnabled
                                service?.setCameraEnabled(next)
                                isCameraEnabled = next
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isCameraEnabled) "Kamerayı kapat" else "Kamerayı aç")
                        }
                        FilledTonalButton(
                            onClick = {
                                if (app.webRtcManager.switchCamera()) {
                                    isFrontCamera = !isFrontCamera
                                }
                            },
                            enabled = true,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isFrontCamera) "Ön kamera" else "Arka kamera")
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            isLowDataMode = !isLowDataMode
                            app.webRtcManager.setLowDataMode(isLowDataMode)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isLowDataMode) "Düşük veri modu: Açık (360p / 10 FPS)" else "Düşük veri modunu aç")
                    }
                }

                // Bottom Control Actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    FilledTonalButton(
                        onClick = { enterLocked() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Bedtime, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.camera_black_screen))
                    }

                    Button(
                        onClick = {
                            val stopIntent = Intent(context, CameraMonitorService::class.java)
                            context.stopService(stopIntent)
                            onExitCameraMode()
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.camera_exit_button))
                    }
                }
            }
        }

        // Locked black screen: a barely visible hint that fades out on its own.
        // It must stay extremely dim and transient — a static bright element is
        // invisible on an AMOLED while still burning the panel over hours.
        if (isLocked && showUnlockHint) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        modifier = Modifier
                            .width(48.dp)
                            .height(3.dp)
                            .background(Color(0xFF2A2A2A), RoundedCornerShape(2.dp))
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.camera_unlock_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF3A3A3A)
                    )
                }
            }
        }
    }

    if (showRenameDialog) {
        var tempName by remember { mutableStateOf(cameraName) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(stringResource(R.string.dialog_rename_camera_title)) },
            text = {
                OutlinedTextField(
                    value = tempName,
                    onValueChange = { if (it.codePoints().count() <= 32) tempName = it },
                    label = { Text(stringResource(R.string.dialog_camera_name_label)) },
                    singleLine = true,
                    supportingText = { Text("${tempName.codePoints().count()}/32") }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val sanitized = sanitizeDeviceName(tempName)
                        if (sanitized.isNotEmpty()) {
                            securityRepo.setDeviceName(sanitized)
                            cameraName = sanitized
                            service?.broadcastRename(sanitized)
                        }
                        showRenameDialog = false
                    }
                ) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun CameraPausedStandbyView(
    activeViewers: Int,
    pairedViewers: Int,
    onResume: () -> Unit,
    onExit: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.PauseCircleOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(72.dp)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.camera_paused_title),
            style = MaterialTheme.typography.headlineMedium,
            color = Color.White
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Default.Visibility,
                        contentDescription = stringResource(R.string.cd_active_viewers),
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(
                            R.string.camera_viewers_count,
                            activeViewers,
                            SecurityRepository.MAX_CONCURRENT_VIEWERS
                        ),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        Icons.Default.Group,
                        contentDescription = stringResource(R.string.cd_paired_viewers),
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = stringResource(
                            R.string.camera_paired_viewers_count,
                            pairedViewers,
                            SecurityRepository.MAX_PAIRED_VIEWERS
                        ),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.camera_paused_description),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(32.dp))
        Button(
            onClick = onResume,
            modifier = Modifier.fillMaxWidth(0.8f)
        ) {
            Text(stringResource(R.string.start_camera_mode))
        }
        Spacer(modifier = Modifier.height(12.dp))
        OutlinedButton(
            onClick = onExit,
            modifier = Modifier.fillMaxWidth(0.8f)
        ) {
            Text(stringResource(R.string.exit_camera_mode))
        }
    }
}
