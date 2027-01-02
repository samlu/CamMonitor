package com.a0soft.gphone.camonitor.tracking

import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.tracking.FollowModeCommand
import com.a0soft.gphone.camonitor.data.tracking.FollowModeNotice
import com.a0soft.gphone.camonitor.data.tracking.FollowModePauseReason
import com.a0soft.gphone.camonitor.data.tracking.FollowModePhase
import com.a0soft.gphone.camonitor.data.tracking.FollowModeStateMachine
import com.a0soft.gphone.camonitor.data.tracking.NormalizedRect
import com.a0soft.gphone.camonitor.data.tracking.RawDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowModeStateMachineTest {

    private fun connectedStatus(
        available: Boolean = true,
        hasHome: Boolean = false,
        asleep: Boolean = false,
        handleActive: Boolean = false,
        busy: Boolean = false
    ) = ControlCommand.GimbalStatus(
        available = available,
        state = if (available) ControlCommand.GimbalStatus.STATE_CONNECTED else ControlCommand.GimbalStatus.STATE_UNAVAILABLE,
        hasHome = hasHome,
        asleep = asleep,
        handleActive = handleActive,
        busy = busy
    )

    private fun personAt(cx: Float, cy: Float) = RawDetection(
        label = "person",
        score = 0.90f,
        box = NormalizedRect(cx - 0.1f, cy - 0.2f, cx + 0.1f, cy + 0.2f).clamped()
    )

    @Test
    fun `full lifecycle init, select, track, manual untrack never triggers auto-return`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(hasHome = true), 0L)
        assertEquals(FollowModePhase.INITIALIZING, sm.uiState.phase)

        sm.onDetectorReady(100L)
        assertEquals(FollowModePhase.SELECTING, sm.uiState.phase)

        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        assertEquals(1, sm.uiState.visibleObjects.size)

        // Tap empty area -> not consumed
        val (emptyHit, emptyCmds) = sm.onOverlayTap(0.05f, 0.05f, 0.02f, 0.02f, 250L)
        assertFalse(emptyHit)
        assertTrue(emptyCmds.isEmpty())

        // Tap person -> lock and track
        val (hit, lockCmds) = sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 300L)
        assertTrue(hit)
        assertTrue(lockCmds.isEmpty())
        assertEquals(FollowModePhase.TRACKING, sm.uiState.phase)

        val moveCmds = sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 425L)
        assertTrue(moveCmds.any { it is FollowModeCommand.Move })

        // Tap active green box -> manual untrack + Stop
        val (untrackHit, untrackCmds) = sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 500L)
        assertTrue(untrackHit)
        assertEquals(listOf(FollowModeCommand.Stop), untrackCmds)
        assertEquals(FollowModePhase.SELECTING, sm.uiState.phase)

        // Wait well past 15s -> manual untrack must NEVER emit GoHome or Recenter
        val laterCmds = sm.onTick(25_000L)
        assertTrue(laterCmds.isEmpty())
    }

    @Test
    fun `target lost stops at 300ms, untracks at 3s, and triggers GoHome at 15s when hasHome is true`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(hasHome = true), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)
        assertEquals(FollowModePhase.TRACKING, sm.uiState.phase)

        // Target disappears at t=1000
        sm.onDetections(emptyList(), 0, 1_000L)
        assertEquals(FollowModePhase.LOST_GRACE, sm.uiState.phase)

        // At t=1300 (300ms elapsed) -> one-shot Stop
        val stopCmds = sm.onTick(1_300L)
        assertEquals(listOf(FollowModeCommand.Stop), stopCmds)

        // At t=3999 -> still in LOST_GRACE, no duplicate Stop
        assertTrue(sm.onTick(3_999L).isEmpty())
        assertEquals(FollowModePhase.LOST_GRACE, sm.uiState.phase)

        // At t=4000 (3s elapsed) -> auto-untrack to SELECTING without redundant Stop or stale ghost box
        val untrackCmds = sm.onTick(4_000L)
        assertTrue(untrackCmds.isEmpty())
        assertEquals(FollowModePhase.SELECTING, sm.uiState.phase)
        assertEquals(FollowModeNotice.TARGET_LOST, sm.uiState.notice)
        assertTrue(sm.uiState.visibleObjects.isEmpty())
        val (staleHit, staleCmds) = sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 4_050L)
        assertFalse(staleHit)
        assertTrue(staleCmds.isEmpty())

        // At t=15999 -> not yet 15s from loss (1000 + 15000 = 16000)
        assertTrue(sm.onTick(15_999L).isEmpty())

        // At t=16000 -> one-shot GoHome
        val returnCmds = sm.onTick(16_000L)
        assertEquals(listOf(FollowModeCommand.GoHome), returnCmds)
        assertEquals(FollowModeNotice.RETURNING_HOME, sm.uiState.notice)

        // Subsequent ticks do not re-emit GoHome
        assertTrue(sm.onTick(20_000L).isEmpty())
    }

    @Test
    fun `target lost triggers Recenter at 15s when hasHome is false`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(hasHome = false), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        sm.onDetections(emptyList(), 0, 1_000L)
        sm.onTick(1_300L)
        sm.onTick(4_000L)
        val returnCmds = sm.onTick(16_000L)
        assertEquals(listOf(FollowModeCommand.Recenter), returnCmds)
        assertEquals(FollowModeNotice.RETURNING_CENTER, sm.uiState.notice)
    }

    @Test
    fun `selecting a new subject before 15s cancels pending auto-return`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(hasHome = true), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        sm.onDetections(emptyList(), 0, 1_000L)
        sm.onTick(4_000L)
        assertEquals(FollowModePhase.SELECTING, sm.uiState.phase)

        // New person appears and is tapped at t=8000
        sm.onDetections(listOf(personAt(0.30f, 0.50f)), 0, 8_000L)
        val (hit, _) = sm.onOverlayTap(0.30f, 0.50f, 0.02f, 0.02f, 8_100L)
        assertTrue(hit)
        assertEquals(FollowModePhase.TRACKING, sm.uiState.phase)

        assertTrue(sm.onTick(20_000L).isEmpty())
    }

    @Test
    fun `pauses on handleActive, busy, asleep, and turns off when unavailable`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        val pauseHandle = sm.onGimbalStatus(connectedStatus(handleActive = true), 300L)
        assertEquals(listOf(FollowModeCommand.Stop), pauseHandle)
        assertEquals(FollowModePhase.PAUSED, sm.uiState.phase)
        assertEquals(FollowModePauseReason.HANDLE_ACTIVE, sm.uiState.pauseReason)

        // While paused, detections emit no move commands
        val pausedMoves = sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 425L)
        assertTrue(pausedMoves.isEmpty())

        // Resume when handle released
        sm.onGimbalStatus(connectedStatus(handleActive = false), 500L)
        assertEquals(FollowModePhase.TRACKING, sm.uiState.phase)

        // Busy blocker
        sm.onGimbalStatus(connectedStatus(busy = true), 600L)
        assertEquals(FollowModePauseReason.BUSY, sm.uiState.pauseReason)

        // Asleep blocker
        sm.onGimbalStatus(connectedStatus(asleep = true), 700L)
        assertEquals(FollowModePauseReason.ASLEEP, sm.uiState.pauseReason)

        // Camera reports gimbal unavailable -> turns OFF cleanly
        val offCmds = sm.onGimbalStatus(connectedStatus(available = false), 800L)
        assertTrue(offCmds.isEmpty())
        assertEquals(FollowModePhase.OFF, sm.uiState.phase)
    }

    @Test
    fun `detector init failure transitions to OFF with INIT_FAILED notice expiring after 3s`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(), 0L)
        assertEquals(FollowModePhase.INITIALIZING, sm.uiState.phase)

        val cmds = sm.onDetectorFailed(500L)
        assertTrue(cmds.isEmpty())
        assertEquals(FollowModePhase.OFF, sm.uiState.phase)
        assertEquals(FollowModeNotice.INIT_FAILED, sm.uiState.notice)

        sm.onTick(3_499L)
        assertEquals(FollowModeNotice.INIT_FAILED, sm.uiState.notice)
        sm.onTick(3_500L)
        assertEquals(FollowModeNotice.NONE, sm.uiState.notice)
    }

    @Test
    fun `paused target expiration drops to SELECTING without arming auto-return and blocker suppresses 15s return`() {
        // Expired target while PAUSED drops to SELECTING without arming 15s auto-return
        val smPaused = FollowModeStateMachine()
        smPaused.startInitializing(connectedStatus(hasHome = true), 0L)
        smPaused.onDetectorReady(100L)
        smPaused.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        smPaused.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)
        smPaused.onGimbalStatus(connectedStatus(hasHome = true, asleep = true), 300L)
        assertEquals(FollowModePhase.PAUSED, smPaused.uiState.phase)

        smPaused.onDetections(emptyList(), 0, 500L)
        smPaused.onDetections(emptyList(), 0, 4_000L)
        assertEquals(FollowModePhase.SELECTING, smPaused.uiState.phase)
        smPaused.onGimbalStatus(connectedStatus(hasHome = true, asleep = false), 5_000L)
        assertTrue(smPaused.onTick(25_000L).isEmpty())

        // Blocker active at 15s deadline suppresses GoHome
        val smBlocked = FollowModeStateMachine()
        smBlocked.startInitializing(connectedStatus(hasHome = true), 0L)
        smBlocked.onDetectorReady(100L)
        smBlocked.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        smBlocked.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)
        smBlocked.onDetections(emptyList(), 0, 1_000L)
        smBlocked.onTick(1_300L)
        smBlocked.onTick(4_000L)
        smBlocked.onGimbalStatus(connectedStatus(hasHome = true, busy = true), 15_000L)
        assertEquals(FollowModePhase.SELECTING, smBlocked.uiState.phase)
        assertEquals(FollowModePauseReason.BUSY, smBlocked.uiState.pauseReason)
        assertTrue(smBlocked.onTick(16_000L).isEmpty())
    }

    @Test
    fun `untrackManual with nowMs filters stale ghost tracks during LOST_GRACE`() {
        val sm = FollowModeStateMachine()
        sm.startInitializing(connectedStatus(), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        // Lost at 1000ms (lastSeen=200ms); at 1500ms age is 1300ms > 400ms unselectedPersistenceMs
        sm.onDetections(emptyList(), 0, 1_000L)
        assertEquals(FollowModePhase.LOST_GRACE, sm.uiState.phase)
        val cmds = sm.untrackManual(1_500L)
        assertEquals(listOf(FollowModeCommand.Stop), cmds)
        assertEquals(FollowModePhase.SELECTING, sm.uiState.phase)
        assertTrue(sm.uiState.visibleObjects.isEmpty())
    }
}
