package com.a0soft.gphone.camonitor.data.tracking

import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Closed-loop damped PD visual servo controller with hysteresis deadband,
 * non-reversing derivative braking, post-stop braking cooldown, inverse
 * display-to-camera rotation, and quadratic-curve pre-compensation for `om7lib`.
 */
class ActiveTrackServoController(
    private val engageDeadband: Float = DEFAULT_ENGAGE_DEADBAND,
    private val settleDeadband: Float = DEFAULT_SETTLE_DEADBAND,
    private val kp: Float = DEFAULT_KP,
    private val kd: Float = DEFAULT_KD,
    private val errorSmoothingAlpha: Float = DEFAULT_ERROR_SMOOTHING_ALPHA,
    private val maxLinearOutput: Float = DEFAULT_MAX_LINEAR_OUTPUT,
    private val maxCommandOutput: Float = DEFAULT_MAX_COMMAND_OUTPUT,
    private val postStopCooldownMs: Long = DEFAULT_POST_STOP_COOLDOWN_MS,
    private val cooldownOverrideError: Float = DEFAULT_COOLDOWN_OVERRIDE_ERROR
) {
    private var lastUpdateMs: Long? = null
    private var lastStopMs: Long? = null
    private var smoothedEx = 0f
    private var smoothedEy = 0f
    private var prevSmoothedEx = 0f
    private var prevSmoothedEy = 0f
    private var isPanMoving = false
    private var isTiltMoving = false
    private var wasMoving = false

    fun computeCommand(
        box: NormalizedRect,
        label: String,
        userRotationDeg: Int,
        nowMs: Long
    ): ActiveTrackCommand? {
        val (tx, ty) = framingPoint(box, label)
        val displayEx = tx - 0.5f
        val displayEy = 0.5f - ty
        val (rawCamEx, rawCamEy) = displayToCameraError(displayEx, displayEy, userRotationDeg)

        val prevMs = lastUpdateMs
        val dtSec = if (prevMs == null) {
            DEFAULT_DT_SEC
        } else {
            ((nowMs - prevMs) / 1000f).coerceIn(MIN_DT_SEC, MAX_DT_SEC)
        }
        lastUpdateMs = nowMs

        if (prevMs == null) {
            smoothedEx = rawCamEx
            smoothedEy = rawCamEy
            prevSmoothedEx = rawCamEx
            prevSmoothedEy = rawCamEy
        } else {
            prevSmoothedEx = smoothedEx
            prevSmoothedEy = smoothedEy
            smoothedEx += (rawCamEx - smoothedEx) * errorSmoothingAlpha
            smoothedEy += (rawCamEy - smoothedEy) * errorSmoothingAlpha
        }

        val inCooldown = !wasMoving && lastStopMs != null && (nowMs - lastStopMs!!) < postStopCooldownMs
        val effectiveEngage = if (inCooldown) cooldownOverrideError else engageDeadband

        // Per-axis hysteresis deadband to prevent micro-hunting around center.
        isPanMoving = if (isPanMoving) {
            abs(smoothedEx) >= settleDeadband
        } else {
            abs(smoothedEx) > effectiveEngage
        }
        isTiltMoving = if (isTiltMoving) {
            abs(smoothedEy) >= settleDeadband
        } else {
            abs(smoothedEy) > effectiveEngage
        }

        if (!isPanMoving && !isTiltMoving) {
            val stopNeeded = wasMoving
            wasMoving = false
            if (stopNeeded) {
                lastStopMs = nowMs
                return ActiveTrackCommand.Stop
            }
            return null
        }

        val dx = ((smoothedEx - prevSmoothedEx) / dtSec).coerceIn(-MAX_DERIVATIVE, MAX_DERIVATIVE)
        val dy = ((smoothedEy - prevSmoothedEy) / dtSec).coerceIn(-MAX_DERIVATIVE, MAX_DERIVATIVE)

        val linearYaw = if (isPanMoving) computeNonReversingPd(smoothedEx, dx) else 0f
        val linearPitch = if (isTiltMoving) computeNonReversingPd(smoothedEy, dy) else 0f

        val cmdYaw = compensateQuadraticCurve(linearYaw)
        val cmdPitch = compensateQuadraticCurve(linearPitch)

        if (cmdYaw == 0f && cmdPitch == 0f) {
            val stopNeeded = wasMoving
            wasMoving = false
            if (stopNeeded) {
                lastStopMs = nowMs
                return ActiveTrackCommand.Stop
            }
            return null
        }

        wasMoving = true
        return ActiveTrackCommand.Move(
            yaw = cmdYaw,
            pitch = cmdPitch,
            speed = GimbalSpeedPreset.MEDIUM
        )
    }

    private fun computeNonReversingPd(error: Float, derivative: Float): Float {
        val raw = kp * error + kd * derivative
        return when {
            error > 0f -> raw.coerceIn(0f, maxLinearOutput)
            error < 0f -> raw.coerceIn(-maxLinearOutput, 0f)
            else -> 0f
        }
    }

    fun compensateQuadraticCurve(linearOutput: Float): Float {
        if (!linearOutput.isFinite() || linearOutput == 0f) return 0f
        val mag = abs(linearOutput).coerceIn(0f, 1f)
        val compensated = OM7_DEADZONE + (1f - OM7_DEADZONE) * sqrt(mag)
        return (sign(linearOutput) * compensated).coerceIn(-maxCommandOutput, maxCommandOutput)
    }

    fun reset() {
        lastUpdateMs = null
        lastStopMs = null
        smoothedEx = 0f
        smoothedEy = 0f
        prevSmoothedEx = 0f
        prevSmoothedEy = 0f
        isPanMoving = false
        isTiltMoving = false
        wasMoving = false
    }

    companion object {
        const val DEFAULT_ENGAGE_DEADBAND = 0.10f
        const val DEFAULT_SETTLE_DEADBAND = 0.055f
        const val DEFAULT_KP = 1.25f
        const val DEFAULT_KD = 0.20f
        const val DEFAULT_ERROR_SMOOTHING_ALPHA = 0.55f
        const val DEFAULT_MAX_LINEAR_OUTPUT = 0.58f
        const val DEFAULT_MAX_COMMAND_OUTPUT = 0.78f
        const val DEFAULT_POST_STOP_COOLDOWN_MS = 220L
        const val DEFAULT_COOLDOWN_OVERRIDE_ERROR = 0.20f
        const val PERSON_FRAMING_Y_RATIO = 0.26f
        const val PERSON_TOP_CLIP_BLEND_THRESHOLD = 0.10f
        const val PERSON_TOP_CLIP_FRAMING_Y = 0.15f

        private const val OM7_DEADZONE = 0.08f
        private const val MIN_DT_SEC = 0.04f
        private const val MAX_DT_SEC = 0.5f
        private const val DEFAULT_DT_SEC = 0.125f
        private const val MAX_DERIVATIVE = 2.0f

        /**
         * Returns normalized target framing point `(tx, ty)` in display space.
         * People aim at the nose tip (`26%` from top) with a smooth top-edge clip blend
         * (`box.top < 0.10 -> <= 0.15`) so standing up out of frame tilts the gimbal
         * back up without step discontinuities; other objects aim at center (`50%`).
         */
        fun framingPoint(box: NormalizedRect, label: String): Pair<Float, Float> {
            val isPerson = label.trim().lowercase() == "person"
            val ty = if (isPerson) {
                val headY = box.top + box.height * PERSON_FRAMING_Y_RATIO
                if (box.top < PERSON_TOP_CLIP_BLEND_THRESHOLD) {
                    val blend = ((PERSON_TOP_CLIP_BLEND_THRESHOLD - box.top) / PERSON_TOP_CLIP_BLEND_THRESHOLD)
                        .coerceIn(0f, 1f)
                    val clippedTarget = minOf(headY, PERSON_TOP_CLIP_FRAMING_Y)
                    headY + (clippedTarget - headY) * blend
                } else {
                    headY
                }
            } else {
                box.centerY
            }
            return box.centerX to ty
        }

        /**
         * Inverse-rotates display-space error `(ex, ey)` by `-userRotationDeg`
         * into camera-native (`0°`) gimbal axes.
         */
        fun displayToCameraError(ex: Float, ey: Float, userRotationDeg: Int): Pair<Float, Float> {
            val normalized = ((userRotationDeg % 360) + 360) % 360
            return when (normalized) {
                90 -> -ey to ex
                180 -> -ex to -ey
                270 -> ey to -ex
                else -> ex to ey
            }
        }
    }
}
