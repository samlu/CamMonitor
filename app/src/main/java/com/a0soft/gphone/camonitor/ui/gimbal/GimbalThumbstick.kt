package com.a0soft.gphone.camonitor.ui.gimbal

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset
import com.a0soft.gphone.camonitor.ui.theme.StatusLive
import com.a0soft.gphone.camonitor.ui.theme.StatusWarning
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.hypot

const val GIMBAL_CENTER_HOLD_RADIUS = 0.35f
const val GIMBAL_CENTER_HOLD_MS = 600L
const val GIMBAL_DEADZONE_RADIUS = 0.08f
const val GIMBAL_SEND_INTERVAL_MS = 80L
const val GIMBAL_KEEPALIVE_INTERVAL_MS = 150L

/**
 * Pure, JVM-testable throttle & keepalive gate for Viewer joystick updates.
 * Sends immediately on 0 -> non-zero transitions, throttles drags to ~12.5 Hz (80 ms),
 * and emits keepalives every 150 ms while a user holds the puck stationary off-center
 * so the camera's 450 ms deadman timer never falsely stops motion.
 */
class GimbalMoveThrottler(
    private val sendIntervalMs: Long = GIMBAL_SEND_INTERVAL_MS,
    private val keepaliveIntervalMs: Long = GIMBAL_KEEPALIVE_INTERVAL_MS
) {
    private var lastSentMs: Long = Long.MIN_VALUE
    private var active: Boolean = false

    fun shouldSendMove(nowMs: Long, yaw: Float, pitch: Float): Boolean {
        if (!yaw.isFinite() || !pitch.isFinite()) return false
        val isZero = yaw == 0f && pitch == 0f
        if (isZero) return false
        if (!active) {
            active = true
            lastSentMs = nowMs
            return true
        }
        if (nowMs - lastSentMs >= sendIntervalMs) {
            lastSentMs = nowMs
            return true
        }
        return false
    }

    fun shouldSendKeepalive(nowMs: Long): Boolean {
        if (!active) return false
        if (nowMs - lastSentMs >= keepaliveIntervalMs) {
            lastSentMs = nowMs
            return true
        }
        return false
    }

    fun reset() {
        active = false
        lastSentMs = Long.MIN_VALUE
    }
}

/**
 * Circular 2D Pan/Tilt thumbstick adapted from DjiOsmo7Ctl's JoystickPanel.
 * - No Roll axis and no standalone Re-center button.
 * - Holding the center ring for 600 ms fills a progress arc, fires haptic feedback,
 *   and triggers [onCenterHoldRecenter].
 * - Always calls [onRelease] on pointer UP, CANCEL, or composable disposal.
 */
@Composable
fun GimbalThumbstick2D(
    enabled: Boolean,
    onVector: (Float, Float) -> Unit,
    onRelease: () -> Unit,
    onCenterHoldRecenter: () -> Unit,
    modifier: Modifier = Modifier,
    stickSize: Dp = 148.dp,
    onDragActiveChange: (Boolean) -> Unit = {}
) {
    var knobX by remember { mutableFloatStateOf(0f) }
    var knobY by remember { mutableFloatStateOf(0f) }
    var centerHoldProgress by remember { mutableFloatStateOf(0f) }

    val currentOnVector by rememberUpdatedState(onVector)
    val currentOnRelease by rememberUpdatedState(onRelease)
    val currentOnRecenter by rememberUpdatedState(onCenterHoldRecenter)
    val currentOnDragActive by rememberUpdatedState(onDragActiveChange)

    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val recenterPulse = remember { Animatable(0f) }

    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val ringColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    val primaryColor = MaterialTheme.colorScheme.primary
    val puckColor = MaterialTheme.colorScheme.primary

    DisposableEffect(Unit) {
        onDispose {
            currentOnDragActive(false)
            currentOnRelease()
        }
    }

    Canvas(
        modifier = modifier
            .size(stickSize)
            .alpha(if (enabled) 1f else 0.4f)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val center = Offset(size.width / 2f, size.height / 2f)
                    val maxRadius = (minOf(size.width, size.height) / 2f) - 20.dp.toPx()

                    var holdJob: Job? = null
                    var recenterTriggered = false
                    currentOnDragActive(true)

                    fun normFrom(pos: Offset): Pair<Float, Float> {
                        val dx = pos.x - center.x
                        val dy = center.y - pos.y // Up = +pitch (tilt up)
                        val dist = hypot(dx, dy)
                        val clampedDist = dist.coerceAtMost(maxRadius)
                        val scale = if (dist > 0f) clampedDist / dist else 0f
                        val nx = if (maxRadius > 0f) (dx * scale) / maxRadius else 0f
                        val ny = if (maxRadius > 0f) (dy * scale) / maxRadius else 0f
                        return nx to ny
                    }

                    fun cancelCenterHold() {
                        holdJob?.cancel()
                        holdJob = null
                        centerHoldProgress = 0f
                    }

                    fun updateFrom(pos: Offset, isInitialDown: Boolean) {
                        val (nx, ny) = normFrom(pos)
                        val mag = hypot(nx, ny)

                        if (isInitialDown && mag <= GIMBAL_CENTER_HOLD_RADIUS) {
                            knobX = nx
                            knobY = ny
                            holdJob = scope.launch {
                                val stepMs = 30L
                                var elapsed = 0L
                                while (elapsed < GIMBAL_CENTER_HOLD_MS) {
                                    delay(stepMs)
                                    elapsed += stepMs
                                    centerHoldProgress =
                                        (elapsed.toFloat() / GIMBAL_CENTER_HOLD_MS).coerceIn(0f, 1f)
                                }
                                recenterTriggered = true
                                centerHoldProgress = 0f
                                triggerRecenterHaptic(view)
                                scope.launch {
                                    recenterPulse.snapTo(0f)
                                    recenterPulse.animateTo(1f, animationSpec = tween(durationMillis = 360))
                                    recenterPulse.snapTo(0f)
                                }
                                currentOnRelease()
                                currentOnRecenter()
                            }
                            return
                        }

                        if (recenterTriggered) return

                        if (holdJob?.isActive == true && mag <= GIMBAL_CENTER_HOLD_RADIUS) {
                            knobX = nx
                            knobY = ny
                            return
                        }

                        if (mag > GIMBAL_CENTER_HOLD_RADIUS) {
                            cancelCenterHold()
                        }
                        knobX = nx
                        knobY = ny
                        currentOnVector(nx, ny)
                    }

                    try {
                        updateFrom(down.position, isInitialDown = true)
                        drag(down.id) { change ->
                            change.consume()
                            updateFrom(change.position, isInitialDown = false)
                        }
                    } finally {
                        cancelCenterHold()
                        knobX = 0f
                        knobY = 0f
                        currentOnDragActive(false)
                        currentOnRelease()
                    }
                }
            }
    ) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val radius = size.minDimension / 2f - 4.dp.toPx()
        val puckRadius = if (size.minDimension < 140.dp.toPx()) 17.dp.toPx() else 21.dp.toPx()
        val puckMax = (radius - puckRadius).coerceAtLeast(1f)

        // Base disc & border
        drawCircle(color = surfaceColor, radius = radius, center = center)
        drawCircle(color = ringColor, radius = radius, center = center, style = Stroke(width = 1.5.dp.toPx()))

        // Crosshair axes
        drawLine(
            color = ringColor.copy(alpha = 0.5f),
            start = Offset(center.x - radius + 8.dp.toPx(), center.y),
            end = Offset(center.x + radius - 8.dp.toPx(), center.y),
            strokeWidth = 1.dp.toPx()
        )
        drawLine(
            color = ringColor.copy(alpha = 0.5f),
            start = Offset(center.x, center.y - radius + 8.dp.toPx()),
            end = Offset(center.x, center.y + radius - 8.dp.toPx()),
            strokeWidth = 1.dp.toPx()
        )

        // 8% deadzone ring
        drawCircle(
            color = ringColor.copy(alpha = 0.65f),
            radius = puckMax * GIMBAL_DEADZONE_RADIUS,
            center = center,
            style = Stroke(width = 1.dp.toPx())
        )

        // Center-hold 600 ms Re-center progress arc
        if (centerHoldProgress > 0f) {
            val arcRadius = (radius * GIMBAL_CENTER_HOLD_RADIUS + 4.dp.toPx()).coerceAtMost(radius - 6.dp.toPx())
            drawArc(
                color = primaryColor,
                startAngle = -90f,
                sweepAngle = 360f * centerHoldProgress,
                useCenter = false,
                topLeft = Offset(center.x - arcRadius, center.y - arcRadius),
                size = androidx.compose.ui.geometry.Size(arcRadius * 2f, arcRadius * 2f),
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        // Visual confirmation pulse after Re-center fires
        if (recenterPulse.value > 0f) {
            val pulseRadius = radius * (0.35f + 0.65f * recenterPulse.value)
            val pulseAlpha = (1f - recenterPulse.value) * 0.75f
            drawCircle(
                color = primaryColor.copy(alpha = pulseAlpha),
                radius = pulseRadius,
                center = center,
                style = Stroke(width = 3.dp.toPx())
            )
        }

        // Thumb puck
        val puckCenter = Offset(
            x = center.x + knobX * puckMax,
            y = center.y - knobY * puckMax
        )
        drawCircle(
            color = puckColor.copy(alpha = 0.25f),
            radius = puckRadius + 3.dp.toPx(),
            center = puckCenter
        )
        drawCircle(color = puckColor, radius = puckRadius, center = puckCenter)
    }
}

/**
 * Shared 2D Pan/Tilt thumbstick wrapper that enforces 80 ms drag throttling, 150 ms steady-hold
 * keepalives (preventing camera 450 ms deadman false stops), and automatic stop on `ON_PAUSE`.
 * Used by both Viewer Mode (`GimbalOverlayCard`) and Camera Settings (`GimbalSettingsScreen`).
 */
@Composable
fun KeepaliveGimbalThumbstick(
    enabled: Boolean,
    onMove: (yaw: Float, pitch: Float) -> Unit,
    onStop: () -> Unit,
    onCenterHoldRecenter: () -> Unit,
    modifier: Modifier = Modifier,
    stickSize: Dp = 148.dp,
    onDragActiveChange: (Boolean) -> Unit = {}
) {
    val throttler = remember { GimbalMoveThrottler() }
    var heldYaw by remember { mutableFloatStateOf(0f) }
    var heldPitch by remember { mutableFloatStateOf(0f) }
    var isDragging by remember { mutableStateOf(false) }

    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnStop by rememberUpdatedState(onStop)
    val currentOnDragActive by rememberUpdatedState(onDragActiveChange)
    val lifecycleOwner = LocalLifecycleOwner.current

    fun stopActiveHold() {
        val wasActive = heldYaw != 0f || heldPitch != 0f
        heldYaw = 0f
        heldPitch = 0f
        throttler.reset()
        if (isDragging) {
            isDragging = false
            currentOnDragActive(false)
        }
        if (wasActive) currentOnStop()
    }

    // Stop motion and keepalives immediately when the host Activity pauses/loses focus
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                stopActiveHold()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Periodic 150 ms keepalive while puck is held stationary off-center
    LaunchedEffect(isDragging, enabled) {
        if (!isDragging || !enabled) return@LaunchedEffect
        while (isActive) {
            delay(50L)
            val now = android.os.SystemClock.elapsedRealtime()
            if ((heldYaw != 0f || heldPitch != 0f) && throttler.shouldSendKeepalive(now)) {
                currentOnMove(heldYaw, heldPitch)
            }
        }
    }

    GimbalThumbstick2D(
        enabled = enabled,
        onVector = { yaw, pitch ->
            heldYaw = yaw
            heldPitch = pitch
            val now = android.os.SystemClock.elapsedRealtime()
            if (throttler.shouldSendMove(now, yaw, pitch)) {
                currentOnMove(yaw, pitch)
            }
        },
        onRelease = {
            stopActiveHold()
        },
        onCenterHoldRecenter = {
            if (enabled) onCenterHoldRecenter()
        },
        modifier = modifier,
        stickSize = stickSize,
        onDragActiveChange = { active ->
            isDragging = active
            currentOnDragActive(active)
        }
    )
}

/**
 * Floating Viewer Mode overlay hosting Pan/Tilt thumbstick, S/M/F speed chips,
 * Set Home / Go Home controls, and live status badge.
 */
@Composable
fun GimbalOverlayCard(
    status: ControlCommand.GimbalStatus,
    selectedSpeed: GimbalSpeedPreset,
    isLandscape: Boolean,
    onSelectSpeed: (GimbalSpeedPreset) -> Unit,
    onMove: (yaw: Float, pitch: Float) -> Unit,
    onStop: () -> Unit,
    onRecenter: () -> Unit,
    onSetHomeConfirmed: () -> Unit,
    onGoHome: () -> Unit,
    onCancelAutoOp: () -> Unit,
    onDragActiveChange: (Boolean) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showSetHomeConfirm by remember { mutableStateOf(false) }

    val isConnected = status.state == ControlCommand.GimbalStatus.STATE_CONNECTED
    val controlsEnabled = isConnected && !status.asleep && !status.handleActive && !status.busy

    val statusHint = when {
        status.error == ControlCommand.GimbalStatus.ERROR_SHARED_APP ->
            stringResource(R.string.gimbal_status_shared_app)
        status.error == ControlCommand.GimbalStatus.ERROR_BT_OFF ->
            stringResource(R.string.gimbal_status_bt_off)
        status.error == ControlCommand.GimbalStatus.ERROR_PERMISSION ->
            stringResource(R.string.gimbal_status_permission_needed)
        !isConnected -> stringResource(R.string.gimbal_status_offline)
        status.asleep -> stringResource(R.string.gimbal_status_asleep)
        status.handleActive -> stringResource(R.string.gimbal_status_handle_active)
        status.busy -> stringResource(R.string.gimbal_status_busy)
        status.autoOp == ControlCommand.GimbalStatus.AUTO_OP_RECENTER ->
            stringResource(R.string.gimbal_status_recentering)
        status.autoOp == ControlCommand.GimbalStatus.AUTO_OP_GO_HOME ->
            stringResource(R.string.gimbal_status_going_home)
        else -> null
    }

    val headerContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val panStr = status.pan?.let { "%.0f°".format(it) } ?: "--°"
            val pitchStr = status.pitch?.let { "%.0f°".format(it) } ?: "--°"
            val statusTint = if (isConnected) StatusLive else MaterialTheme.colorScheme.onSurfaceVariant
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "P $panStr T $pitchStr",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = if (isLandscape) 10.sp else 11.sp
                    ),
                    color = statusTint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                status.bat?.let { bat ->
                    val batTint = when {
                        !isConnected -> MaterialTheme.colorScheme.onSurfaceVariant
                        bat <= 20 -> StatusWarning
                        else -> StatusLive
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        Icon(
                            imageVector = if (bat <= 20) Icons.Default.BatteryAlert else Icons.Default.BatteryStd,
                            contentDescription = null,
                            tint = batTint,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "$bat%",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = if (isLandscape) 10.sp else 11.sp
                            ),
                            color = batTint,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(26.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.action_close),
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }

    val hintContent: @Composable () -> Unit = {
        if (statusHint != null) {
            Text(
                text = statusHint,
                style = MaterialTheme.typography.labelSmall,
                color = if (status.error != null || status.asleep || status.busy || status.handleActive) {
                    StatusWarning
                } else {
                    MaterialTheme.colorScheme.primary
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    val stickContent: @Composable () -> Unit = {
        KeepaliveGimbalThumbstick(
            enabled = controlsEnabled,
            onMove = onMove,
            onStop = onStop,
            onCenterHoldRecenter = onRecenter,
            stickSize = if (isLandscape) 128.dp else 148.dp,
            onDragActiveChange = onDragActiveChange
        )
    }

    val speedChipsContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
        ) {
            listOf(
                GimbalSpeedPreset.SLOW to R.string.gimbal_speed_short_slow,
                GimbalSpeedPreset.MEDIUM to R.string.gimbal_speed_short_medium,
                GimbalSpeedPreset.FAST to R.string.gimbal_speed_short_fast
            ).forEach { (preset, labelRes) ->
                val selected = selectedSpeed == preset
                FilterChip(
                    selected = selected,
                    onClick = { onSelectSpeed(preset) },
                    label = {
                        Text(
                            text = stringResource(labelRes),
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 11.sp
                        )
                    },
                    modifier = Modifier.height(28.dp)
                )
            }
        }
    }

    val isAutoMoving = status.autoOp != ControlCommand.GimbalStatus.AUTO_OP_NONE
    val setHomeButton: @Composable (Modifier) -> Unit = { btnModifier ->
        OutlinedButton(
            onClick = { showSetHomeConfirm = true },
            enabled = isConnected && !status.asleep,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            modifier = btnModifier.height(32.dp)
        ) {
            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.gimbal_set_home),
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }
    val goHomeButton: @Composable (Modifier) -> Unit = { btnModifier ->
        FilledTonalButton(
            onClick = {
                if (isAutoMoving) onCancelAutoOp() else onGoHome()
            },
            enabled = isAutoMoving || (controlsEnabled && status.hasHome),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            modifier = btnModifier.height(32.dp)
        ) {
            Icon(Icons.Default.Home, contentDescription = null, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = stringResource(
                    if (isAutoMoving) R.string.action_cancel else R.string.gimbal_go_home
                ),
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false
            )
        }
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.90f),
        tonalElevation = 4.dp,
        modifier = modifier.width(if (isLandscape) 316.dp else 228.dp)
    ) {
        if (isLandscape) {
            // Compact side-by-side landscape layout so every widget fits above the bottom HUD bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    stickContent()
                    Text(
                        text = stringResource(R.string.gimbal_center_hold_hint),
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    headerContent()
                    hintContent()
                    speedChipsContent()
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        setHomeButton(Modifier.fillMaxWidth())
                        goHomeButton(Modifier.fillMaxWidth())
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                headerContent()
                hintContent()
                stickContent()
                Text(
                    text = stringResource(R.string.gimbal_center_hold_hint),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                speedChipsContent()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    setHomeButton(Modifier.weight(1f))
                    goHomeButton(Modifier.weight(1f))
                }
            }
        }
    }

    if (showSetHomeConfirm) {
        AlertDialog(
            onDismissRequest = { showSetHomeConfirm = false },
            title = { Text(stringResource(R.string.gimbal_set_home_confirm_title)) },
            text = { Text(stringResource(R.string.gimbal_set_home_confirm_message)) },
            confirmButton = {
                Button(onClick = {
                    showSetHomeConfirm = false
                    onSetHomeConfirmed()
                }) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSetHomeConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

/**
 * Plays a distinct double-pulse touch haptic when center-hold Re-center triggers.
 * Uses `VibrationAttributes.USAGE_TOUCH` (API 33+) / `AudioAttributes` (API 28–32) so OS Touch
 * feedback preferences are respected, falling back to `View.performHapticFeedback` if unavailable.
 */
private fun triggerRecenterHaptic(view: View) {
    val context = view.context
    val playedViaVibrator = try {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator != null && vibrator.hasVibrator()) {
            val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
            } else {
                VibrationEffect.createWaveform(longArrayOf(0L, 40L, 30L, 40L), -1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(
                    effect,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
            true
        } else {
            false
        }
    } catch (_: Exception) {
        false
    }
    if (!playedViaVibrator) {
        view.performHapticFeedback(
            HapticFeedbackConstants.LONG_PRESS,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
        )
    }
}
