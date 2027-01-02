package com.a0soft.gphone.camonitor.ui.tracking

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.data.tracking.FollowModeClassFilter
import com.a0soft.gphone.camonitor.data.tracking.FollowModeNotice
import com.a0soft.gphone.camonitor.data.tracking.FollowModePauseReason
import com.a0soft.gphone.camonitor.data.tracking.FollowModePhase
import com.a0soft.gphone.camonitor.data.tracking.FollowModeServoController
import com.a0soft.gphone.camonitor.data.tracking.FollowModeUiState
import com.a0soft.gphone.camonitor.ui.theme.CyanPrimary
import com.a0soft.gphone.camonitor.ui.theme.StatusLive
import com.a0soft.gphone.camonitor.ui.theme.StatusWarning
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pixel-aligned bounding box overlay sized identically to the WebRTC `SurfaceViewRenderer`.
 * Taps inside boxes select or untrack without toggling HUD visibility; empty taps delegate through.
 */
@Composable
fun FollowModeOverlay(
    state: FollowModeUiState,
    onOverlayTap: (nx: Float, ny: Float, slopX: Float, slopY: Float) -> Boolean,
    onTapEmpty: () -> Unit,
    onDoubleTapEmpty: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val slopPx = with(density) { 12.dp.toPx() }
    val selectStrokePx = with(density) { 2.dp.toPx() }
    val trackStrokePx = with(density) { 3.dp.toPx() }
    val cornerRadiusPx = with(density) { 8.dp.toPx() }
    val bracketLenPx = with(density) { 20.dp.toPx() }
    val pillPadHPx = with(density) { 6.dp.toPx() }
    val pillPadVPx = with(density) { 2.dp.toPx() }
    val pillCornerPx = with(density) { 6.dp.toPx() }
    val dashOnPx = with(density) { 8.dp.toPx() }
    val dashOffPx = with(density) { 6.dp.toPx() }
    val reticleDotPx = with(density) { 4.dp.toPx() }
    val reticleRingPx = with(density) { 8.dp.toPx() }

    val labelStyle = TextStyle(
        color = Color.Black,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold
    )
    val hintStyle = TextStyle(
        color = Color.White,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium
    )

    val followingPrefix = stringResource(R.string.follow_mode_following_fmt)
    val unfollowHint = stringResource(R.string.follow_mode_box_tap_to_unfollow)

    // Pre-localize labels for visible objects during composition.
    val labelsByTrackId = state.visibleObjects.associate { obj ->
        val baseLabel = localizedCocoLabel(obj.label)
        val text = when (state.phase) {
            FollowModePhase.SELECTING -> "$baseLabel ${(obj.score * 100f).roundToInt().coerceIn(0, 100)}%"
            else -> followingPrefix.format(baseLabel)
        }
        obj.trackId to text
    }

    Canvas(
        modifier = modifier.pointerInput(state.phase) {
            detectTapGestures(
                onTap = { offset ->
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    if (w > 0f && h > 0f) {
                        val consumed = onOverlayTap(
                            offset.x / w,
                            offset.y / h,
                            slopPx / w,
                            slopPx / h
                        )
                        if (consumed) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        } else {
                            onTapEmpty()
                        }
                    } else {
                        onTapEmpty()
                    }
                },
                onDoubleTap = { onDoubleTapEmpty() }
            )
        }
    ) {
        val canvasW = size.width
        val canvasH = size.height
        if (canvasW <= 0f || canvasH <= 0f) return@Canvas

        for (obj in state.visibleObjects) {
            val left = obj.box.left * canvasW
            val top = obj.box.top * canvasH
            val rectW = (obj.box.width * canvasW).coerceAtLeast(1f)
            val rectH = (obj.box.height * canvasH).coerceAtLeast(1f)
            val labelText = labelsByTrackId[obj.trackId] ?: continue

            when (state.phase) {
                FollowModePhase.SELECTING -> {
                    drawRoundRect(
                        color = CyanPrimary.copy(alpha = 0.10f),
                        topLeft = Offset(left, top),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx)
                    )
                    drawRoundRect(
                        color = CyanPrimary.copy(alpha = 0.90f),
                        topLeft = Offset(left, top),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
                        style = Stroke(width = selectStrokePx)
                    )
                    drawLabelPill(
                        textMeasurer = textMeasurer,
                        text = labelText,
                        style = labelStyle,
                        bgColor = CyanPrimary.copy(alpha = 0.92f),
                        anchorX = left,
                        anchorTopY = top,
                        padH = pillPadHPx,
                        padV = pillPadVPx,
                        cornerRadius = pillCornerPx
                    )
                }

                FollowModePhase.TRACKING -> {
                    drawCornerBrackets(
                        left = left,
                        top = top,
                        width = rectW,
                        height = rectH,
                        color = StatusLive,
                        strokeWidth = trackStrokePx,
                        armLength = bracketLenPx.coerceAtMost(minOf(rectW, rectH) * 0.35f)
                    )
                    val (fx, fy) = FollowModeServoController.framingPoint(obj.box, obj.label)
                    val reticleCenter = Offset(fx * canvasW, fy * canvasH)
                    drawCircle(
                        color = StatusLive.copy(alpha = 0.28f),
                        radius = reticleRingPx,
                        center = reticleCenter
                    )
                    drawCircle(
                        color = StatusLive,
                        radius = reticleDotPx,
                        center = reticleCenter
                    )
                    drawLabelPill(
                        textMeasurer = textMeasurer,
                        text = labelText,
                        style = labelStyle,
                        bgColor = StatusLive.copy(alpha = 0.92f),
                        anchorX = left,
                        anchorTopY = top,
                        padH = pillPadHPx,
                        padV = pillPadVPx,
                        cornerRadius = pillCornerPx
                    )
                    drawBottomHintPill(
                        textMeasurer = textMeasurer,
                        text = unfollowHint,
                        style = hintStyle,
                        centerX = left + rectW * 0.5f,
                        boxBottomY = top + rectH,
                        padH = pillPadHPx,
                        padV = pillPadVPx,
                        cornerRadius = pillCornerPx
                    )
                }

                FollowModePhase.LOST_GRACE -> {
                    drawRoundRect(
                        color = StatusWarning.copy(alpha = 0.90f),
                        topLeft = Offset(left, top),
                        size = Size(rectW, rectH),
                        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
                        style = Stroke(
                            width = selectStrokePx,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(dashOnPx, dashOffPx), 0f)
                        )
                    )
                    drawLabelPill(
                        textMeasurer = textMeasurer,
                        text = labelText,
                        style = labelStyle,
                        bgColor = StatusWarning.copy(alpha = 0.92f),
                        anchorX = left,
                        anchorTopY = top,
                        padH = pillPadHPx,
                        padV = pillPadVPx,
                        cornerRadius = pillCornerPx
                    )
                }

                FollowModePhase.PAUSED -> {
                    drawCornerBrackets(
                        left = left,
                        top = top,
                        width = rectW,
                        height = rectH,
                        color = StatusWarning,
                        strokeWidth = trackStrokePx,
                        armLength = bracketLenPx.coerceAtMost(minOf(rectW, rectH) * 0.35f)
                    )
                    drawLabelPill(
                        textMeasurer = textMeasurer,
                        text = labelText,
                        style = labelStyle,
                        bgColor = StatusWarning.copy(alpha = 0.92f),
                        anchorX = left,
                        anchorTopY = top,
                        padH = pillPadHPx,
                        padV = pillPadVPx,
                        cornerRadius = pillCornerPx
                    )
                }

                else -> Unit
            }
        }
    }
}

private fun DrawScope.drawCornerBrackets(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    color: Color,
    strokeWidth: Float,
    armLength: Float
) {
    val right = left + width
    val bottom = top + height
    val arm = armLength.coerceAtLeast(8f)

    // Top-left
    drawLine(color, Offset(left, top), Offset(left + arm, top), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(left, top), Offset(left, top + arm), strokeWidth, StrokeCap.Round)
    // Top-right
    drawLine(color, Offset(right, top), Offset(right - arm, top), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(right, top), Offset(right, top + arm), strokeWidth, StrokeCap.Round)
    // Bottom-left
    drawLine(color, Offset(left, bottom), Offset(left + arm, bottom), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(left, bottom), Offset(left, bottom - arm), strokeWidth, StrokeCap.Round)
    // Bottom-right
    drawLine(color, Offset(right, bottom), Offset(right - arm, bottom), strokeWidth, StrokeCap.Round)
    drawLine(color, Offset(right, bottom), Offset(right, bottom - arm), strokeWidth, StrokeCap.Round)
}

private fun DrawScope.drawLabelPill(
    textMeasurer: TextMeasurer,
    text: String,
    style: TextStyle,
    bgColor: Color,
    anchorX: Float,
    anchorTopY: Float,
    padH: Float,
    padV: Float,
    cornerRadius: Float
) {
    val layout = textMeasurer.measure(text, style = style, maxLines = 1)
    val pillW = layout.size.width + padH * 2f
    val pillH = layout.size.height + padV * 2f
    val x = anchorX.coerceIn(0f, (size.width - pillW).coerceAtLeast(0f))
    val preferredY = anchorTopY - pillH - 4f
    val y = if (preferredY >= 0f) preferredY else anchorTopY.coerceIn(0f, (size.height - pillH).coerceAtLeast(0f))

    drawRoundRect(
        color = bgColor,
        topLeft = Offset(x, y),
        size = Size(pillW, pillH),
        cornerRadius = CornerRadius(cornerRadius, cornerRadius)
    )
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(x + padH, y + padV)
    )
}

private fun DrawScope.drawBottomHintPill(
    textMeasurer: TextMeasurer,
    text: String,
    style: TextStyle,
    centerX: Float,
    boxBottomY: Float,
    padH: Float,
    padV: Float,
    cornerRadius: Float
) {
    val layout = textMeasurer.measure(text, style = style, maxLines = 1)
    val pillW = layout.size.width + padH * 2f
    val pillH = layout.size.height + padV * 2f
    val x = (centerX - pillW * 0.5f).coerceIn(0f, (size.width - pillW).coerceAtLeast(0f))
    val preferredY = boxBottomY + 4f
    val y = if (preferredY + pillH <= size.height) {
        preferredY
    } else {
        (boxBottomY - pillH - 4f).coerceIn(0f, (size.height - pillH).coerceAtLeast(0f))
    }

    drawRoundRect(
        color = Color.Black.copy(alpha = 0.65f),
        topLeft = Offset(x, y),
        size = Size(pillW, pillH),
        cornerRadius = CornerRadius(cornerRadius, cornerRadius)
    )
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(x + padH, y + padV)
    )
}

/**
 * Compact floating status pill shown while FollowMode is ON (persists when HUD auto-hides).
 */
@Composable
fun FollowModeStatusPill(
    state: FollowModeUiState,
    onToggleFilter: () -> Unit,
    onUntrack: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeLabel = state.activeLabel?.let { localizedCocoLabel(it) } ?: ""

    val statusText = when {
        state.notice == FollowModeNotice.RETURNING_HOME -> stringResource(R.string.follow_mode_returning_home)
        state.notice == FollowModeNotice.RETURNING_CENTER -> stringResource(R.string.follow_mode_returning_center)
        state.phase == FollowModePhase.INITIALIZING -> stringResource(R.string.follow_mode_starting)
        state.phase == FollowModePhase.LOST_GRACE -> stringResource(R.string.follow_mode_searching)
        state.phase == FollowModePhase.PAUSED -> when (state.pauseReason) {
            FollowModePauseReason.HANDLE_ACTIVE -> stringResource(R.string.follow_mode_paused_handle)
            FollowModePauseReason.BUSY -> stringResource(R.string.follow_mode_paused_busy)
            FollowModePauseReason.ASLEEP -> stringResource(R.string.follow_mode_paused_asleep)
            else -> stringResource(R.string.follow_mode_paused_offline)
        }
        state.phase == FollowModePhase.TRACKING -> stringResource(R.string.follow_mode_following_fmt, activeLabel)
        state.notice == FollowModeNotice.TARGET_LOST -> stringResource(R.string.follow_mode_target_lost)
        state.visibleObjects.isEmpty() -> stringResource(R.string.follow_mode_looking_for_subjects)
        else -> stringResource(R.string.follow_mode_tap_to_follow)
    }

    val dotColor = when (state.phase) {
        FollowModePhase.TRACKING -> StatusLive
        FollowModePhase.LOST_GRACE, FollowModePhase.PAUSED -> StatusWarning
        else -> CyanPrimary
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.widthIn(max = 380.dp)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (state.phase == FollowModePhase.INITIALIZING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = CyanPrimary
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(dotColor, CircleShape)
                )
            }

            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )

            if (state.phase == FollowModePhase.SELECTING) {
                val filterLabel = when (state.classFilter) {
                    FollowModeClassFilter.SUBJECTS_ONLY -> stringResource(R.string.follow_mode_filter_subjects)
                    FollowModeClassFilter.ALL_OBJECTS -> stringResource(R.string.follow_mode_filter_all)
                }
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.clickable(onClick = onToggleFilter)
                ) {
                    Text(
                        text = filterLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            } else if (state.phase == FollowModePhase.TRACKING ||
                state.phase == FollowModePhase.LOST_GRACE ||
                state.phase == FollowModePhase.PAUSED
            ) {
                TextButton(
                    onClick = onUntrack,
                    modifier = Modifier.padding(0.dp)
                ) {
                    Text(
                        text = stringResource(R.string.follow_mode_unfollow),
                        style = MaterialTheme.typography.labelMedium,
                        color = CyanPrimary
                    )
                }
            }

            IconButton(
                onClick = onClose,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.follow_mode_cd_close),
                    tint = Color.LightGray,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
fun localizedCocoLabel(label: String): String {
    val normalized = label.trim().lowercase(Locale.ROOT)
    return when (normalized) {
        "person" -> stringResource(R.string.follow_mode_label_person)
        "dog" -> stringResource(R.string.follow_mode_label_dog)
        "cat" -> stringResource(R.string.follow_mode_label_cat)
        "bird" -> stringResource(R.string.follow_mode_label_bird)
        in FollowModeClassFilter.SUBJECT_LABELS -> stringResource(R.string.follow_mode_label_animal)
        else -> label.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
        }
    }
}
