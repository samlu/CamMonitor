package com.a0soft.gphone.camonitor.tracking

import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackCommand
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackServoController
import com.a0soft.gphone.camonitor.data.tracking.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sign

class ActiveTrackServoControllerTest {

    @Test
    fun `framingPoint uses 26 percent nose tip height for person and 50 percent for animals`() {
        val box = NormalizedRect(0.20f, 0.10f, 0.60f, 0.90f)
        val (px, py) = ActiveTrackServoController.framingPoint(box, "person")
        assertEquals(0.40f, px, 0.001f)
        assertEquals(0.308f, py, 0.001f) // 0.10 + 0.80 * 0.26

        val (dx, dy) = ActiveTrackServoController.framingPoint(box, "dog")
        assertEquals(0.40f, dx, 0.001f)
        assertEquals(0.50f, dy, 0.001f)
    }

    @Test
    fun `top clipped person smoothly boosts framing point up and drives MEDIUM upward tilt`() {
        val clipped = NormalizedRect(0.25f, 0.0f, 0.75f, 0.99f)
        val (_, ty) = ActiveTrackServoController.framingPoint(clipped, "person")
        assertTrue("Expected ty <= 0.15, got $ty", ty <= 0.15f)

        val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f)
        val cmd = servo.computeCommand(clipped, "person", 0, 1_000L)
        assertTrue(cmd is ActiveTrackCommand.Move)
        cmd as ActiveTrackCommand.Move
        assertTrue("Expected positive upward pitch, got ${cmd.pitch}", cmd.pitch > 0f)
        assertEquals(GimbalSpeedPreset.MEDIUM, cmd.speed)
        assertTrue(cmd.pitch <= ActiveTrackServoController.DEFAULT_MAX_COMMAND_OUTPUT)
    }

    @Test
    fun `crouch down then stand up reverses tilt upward smoothly`() {
        val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f)

        val crouchCmd = servo.computeCommand(
            NormalizedRect(0.35f, 0.60f, 0.65f, 0.98f),
            "person",
            0,
            1_000L
        )
        assertTrue(crouchCmd is ActiveTrackCommand.Move)
        crouchCmd as ActiveTrackCommand.Move
        assertTrue("Expected downward pitch on crouch, got ${crouchCmd.pitch}", crouchCmd.pitch < 0f)

        val standCmd = servo.computeCommand(
            NormalizedRect(0.30f, 0.01f, 0.70f, 0.99f),
            "person",
            0,
            1_250L
        )
        assertTrue(standCmd is ActiveTrackCommand.Move)
        standCmd as ActiveTrackCommand.Move
        assertTrue("Expected upward pitch on stand-up, got ${standCmd.pitch}", standCmd.pitch > 0f)
    }

    @Test
    fun `displayToCameraError inverse rotates all four orientations`() {
        val ex = 0.30f
        val ey = 0.10f

        val (x0, y0) = ActiveTrackServoController.displayToCameraError(ex, ey, 0)
        assertEquals(0.30f, x0, 0.001f)
        assertEquals(0.10f, y0, 0.001f)

        val (x90, y90) = ActiveTrackServoController.displayToCameraError(ex, ey, 90)
        assertEquals(-0.10f, x90, 0.001f)
        assertEquals(0.30f, y90, 0.001f)

        val (x180, y180) = ActiveTrackServoController.displayToCameraError(ex, ey, 180)
        assertEquals(-0.30f, x180, 0.001f)
        assertEquals(-0.10f, y180, 0.001f)

        val (x270, y270) = ActiveTrackServoController.displayToCameraError(ex, ey, 270)
        assertEquals(0.10f, x270, 0.001f)
        assertEquals(-0.30f, y270, 0.001f)
    }

    @Test
    fun `hysteresis deadband engages above 0_10, settles below 0_055, and sends Stop once`() {
        val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f, kd = 0f)

        // Inside engage deadband (0.08 < 0.10) -> silent
        assertNull(servo.computeCommand(boxCenteredAt(0.58f, 0.50f), "dog", 0, 1_000L))

        // Outside engage deadband (0.20 > 0.10) -> Move right (positive yaw)
        val move1 = servo.computeCommand(boxCenteredAt(0.70f, 0.50f), "dog", 0, 1_125L)
        assertTrue(move1 is ActiveTrackCommand.Move)
        move1 as ActiveTrackCommand.Move
        assertTrue(move1.yaw > 0f)
        assertEquals(0f, move1.pitch, 0.001f)
        assertEquals(GimbalSpeedPreset.MEDIUM, move1.speed)

        // Between settle (0.055) and engage (0.10): keeps moving
        val move2 = servo.computeCommand(boxCenteredAt(0.575f, 0.50f), "dog", 0, 1_250L)
        assertTrue(move2 is ActiveTrackCommand.Move)

        // Inside settle deadband (0.03 < 0.055): emits single Stop
        val stop = servo.computeCommand(boxCenteredAt(0.53f, 0.50f), "dog", 0, 1_375L)
        assertEquals(ActiveTrackCommand.Stop, stop)

        // Subsequent settled frames stay silent
        assertNull(servo.computeCommand(boxCenteredAt(0.52f, 0.50f), "dog", 0, 1_500L))
    }

    @Test
    fun `always uses MEDIUM speed and caps compensated output at 0_78`() {
        val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f)
        val cmd = servo.computeCommand(boxCenteredAt(0.95f, 0.10f), "dog", 0, 1_000L)
        assertTrue(cmd is ActiveTrackCommand.Move)
        cmd as ActiveTrackCommand.Move
        assertEquals(GimbalSpeedPreset.MEDIUM, cmd.speed)
        assertTrue(abs(cmd.yaw) <= 0.78f)
        assertTrue(abs(cmd.pitch) <= 0.78f)
        assertTrue(cmd.yaw > 0f)
        assertTrue(cmd.pitch > 0f)
    }

    @Test
    fun `derivative braking never reverses command sign`() {
        val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f)
        // Start with large positive error (target high in frame)
        val first = servo.computeCommand(boxCenteredAt(0.50f, 0.10f), "dog", 0, 1_000L)
        assertTrue(first is ActiveTrackCommand.Move && first.pitch > 0f)

        // Rapidly approach center in 125ms while still above center (ey = +0.12)
        // Strong negative derivative would flip naive PD negative; non-reversing clamps to >= 0
        val second = servo.computeCommand(boxCenteredAt(0.50f, 0.38f), "dog", 0, 1_125L)
        if (second is ActiveTrackCommand.Move) {
            assertTrue("Command reversed sign to ${second.pitch}", second.pitch >= 0f)
        }
    }

    @Test
    fun `post-stop cooldown suppresses small re-engagement but allows large error`() {
        val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f)
        // Engage and then settle to trigger Stop at t=1125
        assertTrue(servo.computeCommand(boxCenteredAt(0.50f, 0.25f), "dog", 0, 1_000L) is ActiveTrackCommand.Move)
        assertEquals(ActiveTrackCommand.Stop, servo.computeCommand(boxCenteredAt(0.50f, 0.48f), "dog", 0, 1_125L))

        // Within 220ms cooldown (t=1250), moderate error (0.16 < 0.20) is suppressed
        assertNull(servo.computeCommand(boxCenteredAt(0.50f, 0.34f), "dog", 0, 1_250L))

        // After 220ms cooldown expires (t=1375), error (0.16 > 0.10) engages normally
        assertTrue(servo.computeCommand(boxCenteredAt(0.50f, 0.34f), "dog", 0, 1_375L) is ActiveTrackCommand.Move)

        // Trigger Stop again and verify large error (0.30 > 0.20) overrides cooldown immediately
        assertEquals(ActiveTrackCommand.Stop, servo.computeCommand(boxCenteredAt(0.50f, 0.49f), "dog", 0, 1_500L))
        assertTrue(servo.computeCommand(boxCenteredAt(0.50f, 0.20f), "dog", 0, 1_625L) is ActiveTrackCommand.Move)
    }

    @Test
    fun `closed-loop delayed OM7 simulation converges inside deadband without oscillation`() {
        for (targetAngleDeg in listOf(8f, 16f)) {
            val servo = ActiveTrackServoController()
            val fovDeg = 40f
            val maxRateDps = 40f
            val om7Deadzone = 0.08f
            val stepMs = 125L
            val delaySteps = 3 // ~375ms pipeline latency
            val cmdQueue = ArrayDeque<Float>()
            repeat(delaySteps) { cmdQueue.addLast(0f) }

            var gimbalAngleDeg = 0f
            var appliedRateDps = 0f
            var signChanges = 0
            var lastMoveSign = 0f

            for (i in 0 until 60) {
                val nowMs = i * stepMs
                val normError = (targetAngleDeg - gimbalAngleDeg) / fovDeg
                val ty = (0.5f - normError).coerceIn(0.02f, 0.98f)
                val cmd = servo.computeCommand(boxCenteredAt(0.50f, ty), "dog", 0, nowMs)
                val requestedPitch = when (cmd) {
                    is ActiveTrackCommand.Move -> {
                        val s = sign(cmd.pitch)
                        if (lastMoveSign != 0f && s != 0f && s != lastMoveSign) {
                            signChanges++
                        }
                        if (s != 0f) lastMoveSign = s
                        cmd.pitch
                    }
                    else -> 0f
                }

                cmdQueue.addLast(requestedPitch)
                val delayedCmd = cmdQueue.removeFirst()
                val mag = abs(delayedCmd)
                val desiredRate = if (mag <= om7Deadzone) {
                    0f
                } else {
                    val norm = ((mag - om7Deadzone) / (1f - om7Deadzone)).coerceIn(0f, 1f)
                    sign(delayedCmd) * norm * norm * maxRateDps
                }
                // First-order OM7 motor inertia / ramp (~150ms time constant)
                appliedRateDps += (desiredRate - appliedRateDps) * 0.55f
                gimbalAngleDeg += appliedRateDps * (stepMs / 1000f)
            }

            val finalErrorNorm = abs(targetAngleDeg - gimbalAngleDeg) / fovDeg
            assertTrue(
                "Step ${targetAngleDeg}°: expected final error < 0.10, got $finalErrorNorm",
                finalErrorNorm < 0.10f
            )
            assertTrue(
                "Step ${targetAngleDeg}°: expected minimal reversals (<= 1), got $signChanges",
                signChanges <= 1
            )
        }
    }

    @Test
    fun `compensateQuadraticCurve inverts exact om7lib deadzone curve and bounds output`() {
        val servo = ActiveTrackServoController()
        assertEquals(0f, servo.compensateQuadraticCurve(0f), 0.0001f)
        assertEquals(0.08f + 0.92f * 0.5f, servo.compensateQuadraticCurve(0.25f), 0.0001f)
        assertEquals(-0.78f, servo.compensateQuadraticCurve(-1.0f), 0.0001f)
        assertEquals(0f, servo.compensateQuadraticCurve(Float.NaN), 0.0001f)
    }

    @Test
    fun `physical OM7 angular rate stays in crisp non-oscillating band across errors`() {
        val cases = listOf(
            0.12f to (4.5f..9.0f),
            0.25f to (10.0f..16.0f),
            0.45f to (18.0f..25.0f)
        )
        for ((err, expectedDpsRange) in cases) {
            val servo = ActiveTrackServoController(errorSmoothingAlpha = 1.0f)
            val cmd = servo.computeCommand(boxCenteredAt(0.50f + err, 0.50f), "dog", 0, 1_000L)
            assertTrue("Expected Move for error $err", cmd is ActiveTrackCommand.Move)
            cmd as ActiveTrackCommand.Move
            assertEquals(GimbalSpeedPreset.MEDIUM, cmd.speed)
            val realDps = abs(realOm7Dps(cmd.yaw))
            assertTrue(
                "Error $err -> expected real OM7 rate in $expectedDpsRange °/s, got $realDps °/s (cmd=${cmd.yaw})",
                realDps in expectedDpsRange
            )
        }
    }

    @Test
    fun `smooth top-clip headroom blend has no step discontinuity across box_top sweep`() {
        var prevTy: Float? = null
        for (i in 14 downTo 0) {
            val top = i * 0.01f
            val bottom = (top + 0.90f).coerceAtMost(1.0f)
            val (_, ty) = ActiveTrackServoController.framingPoint(
                NormalizedRect(0.30f, top, 0.70f, bottom),
                "person"
            )
            prevTy?.let { prev ->
                assertTrue("Expected ty non-increasing ($prev -> $ty at top=$top)", ty <= prev + 0.0001f)
                assertTrue(
                    "Unexpected step jump ${prev - ty} at top=$top",
                    abs(prev - ty) <= 0.03f
                )
            }
            prevTy = ty
        }
    }

    @Test
    fun `crouch down then stand up with clipped head converges back onto head without hunting`() {
        val servo = ActiveTrackServoController()
        val fovDeg = 40f
        val stepMs = 125L
        val delaySteps = 3 // ~375ms pipeline delay
        val cmdQueue = ArrayDeque<Float>()
        repeat(delaySteps) { cmdQueue.addLast(0f) }

        var gimbalAngleDeg = 0f
        var appliedRateDps = 0f
        var headAngleDeg = -12f
        val personHeightNorm = 0.75f
        val headOffsetFromTopDeg = personHeightNorm * ActiveTrackServoController.PERSON_FRAMING_Y_RATIO * fovDeg

        fun runPhase(phaseName: String, steps: Int): Int {
            var signChanges = 0
            var lastMoveSign = 0f
            for (i in 0 until steps) {
                val nowMs = (if (phaseName == "crouch") i else 60 + i) * stepMs
                val headScreenY = 0.5f - (headAngleDeg - gimbalAngleDeg) / fovDeg
                val rawTop = headScreenY - personHeightNorm * ActiveTrackServoController.PERSON_FRAMING_Y_RATIO
                val rawBottom = rawTop + personHeightNorm
                val box = NormalizedRect(0.30f, rawTop.coerceIn(0f, 0.98f), 0.70f, rawBottom.coerceIn(0.02f, 1.0f))

                val cmd = servo.computeCommand(box, "person", 0, nowMs)
                val requestedPitch = when (cmd) {
                    is ActiveTrackCommand.Move -> {
                        val s = sign(cmd.pitch)
                        if (lastMoveSign != 0f && s != 0f && s != lastMoveSign) signChanges++
                        if (s != 0f) lastMoveSign = s
                        cmd.pitch
                    }
                    else -> 0f
                }

                cmdQueue.addLast(requestedPitch)
                val delayedCmd = cmdQueue.removeFirst()
                val desiredRate = realOm7Dps(delayedCmd)
                appliedRateDps += (desiredRate - appliedRateDps) * 0.55f
                gimbalAngleDeg += appliedRateDps * (stepMs / 1000f)
            }
            val finalErrNorm = abs(headAngleDeg - gimbalAngleDeg) / fovDeg
            assertTrue(
                "$phaseName: expected head error < 0.10, got $finalErrNorm (head=$headAngleDeg°, gimbal=$gimbalAngleDeg°)",
                finalErrNorm < 0.10f
            )
            assertTrue(
                "$phaseName: expected <= 1 reversal, got $signChanges (headOffset=$headOffsetFromTopDeg°)",
                signChanges <= 1
            )
            return signChanges
        }

        // Phase 1: person crouches down -12°
        runPhase("crouch", 50)

        // Phase 2: person stands up to +4° (delta +16° -> head initially clipped above top edge)
        headAngleDeg = 4f
        runPhase("standUp", 60)
    }

    @Test
    fun `delayed OM7 simulation still converges under 500ms WAN latency`() {
        val servo = ActiveTrackServoController()
        val fovDeg = 40f
        val stepMs = 125L
        val delaySteps = 4 // 500ms WAN latency
        val cmdQueue = ArrayDeque<Float>()
        repeat(delaySteps) { cmdQueue.addLast(0f) }

        val targetAngleDeg = 12f
        var gimbalAngleDeg = 0f
        var appliedRateDps = 0f
        var signChanges = 0
        var lastMoveSign = 0f

        for (i in 0 until 70) {
            val nowMs = i * stepMs
            val normError = (targetAngleDeg - gimbalAngleDeg) / fovDeg
            val ty = (0.5f - normError).coerceIn(0.02f, 0.98f)
            val cmd = servo.computeCommand(boxCenteredAt(0.50f, ty), "dog", 0, nowMs)
            val requestedPitch = when (cmd) {
                is ActiveTrackCommand.Move -> {
                    val s = sign(cmd.pitch)
                    if (lastMoveSign != 0f && s != 0f && s != lastMoveSign) signChanges++
                    if (s != 0f) lastMoveSign = s
                    cmd.pitch
                }
                else -> 0f
            }

            cmdQueue.addLast(requestedPitch)
            val delayedCmd = cmdQueue.removeFirst()
            val desiredRate = realOm7Dps(delayedCmd)
            appliedRateDps += (desiredRate - appliedRateDps) * 0.55f
            gimbalAngleDeg += appliedRateDps * (stepMs / 1000f)
        }

        val finalErrorNorm = abs(targetAngleDeg - gimbalAngleDeg) / fovDeg
        assertTrue("500ms delay: expected final error < 0.10, got $finalErrorNorm", finalErrorNorm < 0.10f)
        assertTrue("500ms delay: expected <= 2 reversals, got $signChanges", signChanges <= 2)
    }

    @Test
    fun `closed-loop 2D Pan and Tilt converges under all four viewer rotations`() {
        val hFovDeg = 60f
        val vFovDeg = 40f
        val stepMs = 125L
        val delaySteps = 3

        for (rotDeg in listOf(0, 90, 180, 270)) {
            val servo = ActiveTrackServoController()
            val yawQueue = ArrayDeque<Float>()
            val pitchQueue = ArrayDeque<Float>()
            repeat(delaySteps) {
                yawQueue.addLast(0f)
                pitchQueue.addLast(0f)
            }

            val targetPanDeg = 14f
            val targetTiltDeg = -10f
            var gimbalPanDeg = 0f
            var gimbalTiltDeg = 0f
            var appliedYawDps = 0f
            var appliedPitchDps = 0f

            for (i in 0 until 70) {
                val nowMs = i * stepMs
                val camEx = (targetPanDeg - gimbalPanDeg) / hFovDeg
                val camEy = (targetTiltDeg - gimbalTiltDeg) / vFovDeg

                // Forward-rotate camera error by +userRotationDeg into viewer display error.
                val (dispEx, dispEy) = when (rotDeg) {
                    90 -> camEy to -camEx
                    180 -> -camEx to -camEy
                    270 -> -camEy to camEx
                    else -> camEx to camEy
                }
                val tx = (0.5f + dispEx).coerceIn(0.02f, 0.98f)
                val ty = (0.5f - dispEy).coerceIn(0.02f, 0.98f)

                val cmd = servo.computeCommand(boxCenteredAt(tx, ty), "dog", rotDeg, nowMs)
                val (reqYaw, reqPitch) = when (cmd) {
                    is ActiveTrackCommand.Move -> cmd.yaw to cmd.pitch
                    else -> 0f to 0f
                }

                yawQueue.addLast(reqYaw)
                pitchQueue.addLast(reqPitch)
                appliedYawDps += (realOm7Dps(yawQueue.removeFirst()) - appliedYawDps) * 0.55f
                appliedPitchDps += (realOm7Dps(pitchQueue.removeFirst()) - appliedPitchDps) * 0.55f
                gimbalPanDeg += appliedYawDps * (stepMs / 1000f)
                gimbalTiltDeg += appliedPitchDps * (stepMs / 1000f)
            }

            val finalPanErr = abs(targetPanDeg - gimbalPanDeg) / hFovDeg
            val finalTiltErr = abs(targetTiltDeg - gimbalTiltDeg) / vFovDeg
            assertTrue("rot=$rotDeg°: pan err $finalPanErr >= 0.10", finalPanErr < 0.10f)
            assertTrue("rot=$rotDeg°: tilt err $finalTiltErr >= 0.10", finalTiltErr < 0.10f)
        }
    }

    @Test
    fun `settled servo ignores small detector jitter inside deadband`() {
        val servo = ActiveTrackServoController()
        // Initial centered frame
        assertNull(servo.computeCommand(boxCenteredAt(0.50f, 0.50f), "dog", 0, 1_000L))

        for (i in 1..20) {
            val jx = if (i % 2 == 0) 0.045f else -0.045f
            val jy = if (i % 3 == 0) 0.045f else -0.045f
            val cmd = servo.computeCommand(boxCenteredAt(0.50f + jx, 0.50f + jy), "dog", 0, 1_000L + i * 125L)
            assertTrue("Unexpected Move during small jitter at frame $i: $cmd", cmd !is ActiveTrackCommand.Move)
        }
    }

    private fun realOm7Dps(cmd: Float, maxRateDps: Float = 40f): Float {
        val mag = abs(cmd)
        if (mag <= 0.08f) return 0f
        val norm = ((mag - 0.08f) / 0.92f).coerceIn(0f, 1f)
        return sign(cmd) * norm * norm * maxRateDps
    }

    private fun boxCenteredAt(cx: Float, cy: Float, halfW: Float = 0.05f, halfH: Float = 0.05f): NormalizedRect {
        return NormalizedRect(cx - halfW, cy - halfH, cx + halfW, cy + halfH).clamped()
    }
}
