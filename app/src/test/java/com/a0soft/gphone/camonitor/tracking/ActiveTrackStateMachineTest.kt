package com.a0soft.gphone.camonitor.tracking

import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackCommand
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackNotice
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackPauseReason
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackPhase
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackStateMachine
import com.a0soft.gphone.camonitor.data.tracking.NormalizedRect
import com.a0soft.gphone.camonitor.data.tracking.RawDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveTrackStateMachineTest {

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
        val sm = ActiveTrackStateMachine()
        sm.startInitializing(connectedStatus(hasHome = true), 0L)
        assertEquals(ActiveTrackPhase.INITIALIZING, sm.uiState.phase)

        sm.onDetectorReady(100L)
        assertEquals(ActiveTrackPhase.SELECTING, sm.uiState.phase)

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
        assertEquals(ActiveTrackPhase.TRACKING, sm.uiState.phase)

        val moveCmds = sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 425L)
        assertTrue(moveCmds.any { it is ActiveTrackCommand.Move })

        // Tap active green box -> manual untrack + Stop
        val (untrackHit, untrackCmds) = sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 500L)
        assertTrue(untrackHit)
        assertEquals(listOf(ActiveTrackCommand.Stop), untrackCmds)
        assertEquals(ActiveTrackPhase.SELECTING, sm.uiState.phase)

        // Wait well past 15s -> manual untrack must NEVER emit GoHome or Recenter
        val laterCmds = sm.onTick(25_000L)
        assertTrue(laterCmds.isEmpty())
    }

    @Test
    fun `target lost stops at 300ms, untracks at 3s, and triggers GoHome at 15s when hasHome is true`() {
        val sm = ActiveTrackStateMachine()
        sm.startInitializing(connectedStatus(hasHome = true), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)
        assertEquals(ActiveTrackPhase.TRACKING, sm.uiState.phase)

        // Target disappears at t=1000
        sm.onDetections(emptyList(), 0, 1_000L)
        assertEquals(ActiveTrackPhase.LOST_GRACE, sm.uiState.phase)

        // At t=1300 (300ms elapsed) -> one-shot Stop
        val stopCmds = sm.onTick(1_300L)
        assertEquals(listOf(ActiveTrackCommand.Stop), stopCmds)

        // At t=3999 -> still in LOST_GRACE, no duplicate Stop
        assertTrue(sm.onTick(3_999L).isEmpty())
        assertEquals(ActiveTrackPhase.LOST_GRACE, sm.uiState.phase)

        // At t=4000 (3s elapsed) -> auto-untrack to SELECTING without redundant Stop or stale ghost box
        val untrackCmds = sm.onTick(4_000L)
        assertTrue(untrackCmds.isEmpty())
        assertEquals(ActiveTrackPhase.SELECTING, sm.uiState.phase)
        assertEquals(ActiveTrackNotice.TARGET_LOST, sm.uiState.notice)
        assertTrue(sm.uiState.visibleObjects.isEmpty())
        val (staleHit, staleCmds) = sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 4_050L)
        assertFalse(staleHit)
        assertTrue(staleCmds.isEmpty())

        // At t=15999 -> not yet 15s from loss (1000 + 15000 = 16000)
        assertTrue(sm.onTick(15_999L).isEmpty())

        // At t=16000 -> one-shot GoHome
        val returnCmds = sm.onTick(16_000L)
        assertEquals(listOf(ActiveTrackCommand.GoHome), returnCmds)
        assertEquals(ActiveTrackNotice.RETURNING_HOME, sm.uiState.notice)

        // Subsequent ticks do not re-emit GoHome
        assertTrue(sm.onTick(20_000L).isEmpty())
    }

    @Test
    fun `target lost triggers Recenter at 15s when hasHome is false`() {
        val sm = ActiveTrackStateMachine()
        sm.startInitializing(connectedStatus(hasHome = false), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        sm.onDetections(emptyList(), 0, 1_000L)
        sm.onTick(1_300L)
        sm.onTick(4_000L)
        val returnCmds = sm.onTick(16_000L)
        assertEquals(listOf(ActiveTrackCommand.Recenter), returnCmds)
        assertEquals(ActiveTrackNotice.RETURNING_CENTER, sm.uiState.notice)
    }

    @Test
    fun `selecting a new subject before 15s cancels pending auto-return`() {
        val sm = ActiveTrackStateMachine()
        sm.startInitializing(connectedStatus(hasHome = true), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        sm.onDetections(emptyList(), 0, 1_000L)
        sm.onTick(4_000L)
        assertEquals(ActiveTrackPhase.SELECTING, sm.uiState.phase)

        // New person appears and is tapped at t=8000
        sm.onDetections(listOf(personAt(0.30f, 0.50f)), 0, 8_000L)
        val (hit, _) = sm.onOverlayTap(0.30f, 0.50f, 0.02f, 0.02f, 8_100L)
        assertTrue(hit)
        assertEquals(ActiveTrackPhase.TRACKING, sm.uiState.phase)

        assertTrue(sm.onTick(20_000L).isEmpty())
    }

    @Test
    fun `pauses on handleActive, busy, asleep, and turns off when unavailable`() {
        val sm = ActiveTrackStateMachine()
        sm.startInitializing(connectedStatus(), 0L)
        sm.onDetectorReady(100L)
        sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        sm.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)

        val pauseHandle = sm.onGimbalStatus(connectedStatus(handleActive = true), 300L)
        assertEquals(listOf(ActiveTrackCommand.Stop), pauseHandle)
        assertEquals(ActiveTrackPhase.PAUSED, sm.uiState.phase)
        assertEquals(ActiveTrackPauseReason.HANDLE_ACTIVE, sm.uiState.pauseReason)

        // While paused, detections emit no move commands
        val pausedMoves = sm.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 425L)
        assertTrue(pausedMoves.isEmpty())

        // Resume when handle released
        sm.onGimbalStatus(connectedStatus(handleActive = false), 500L)
        assertEquals(ActiveTrackPhase.TRACKING, sm.uiState.phase)

        // Busy blocker
        sm.onGimbalStatus(connectedStatus(busy = true), 600L)
        assertEquals(ActiveTrackPauseReason.BUSY, sm.uiState.pauseReason)

        // Asleep blocker
        sm.onGimbalStatus(connectedStatus(asleep = true), 700L)
        assertEquals(ActiveTrackPauseReason.ASLEEP, sm.uiState.pauseReason)

        // Camera reports gimbal unavailable -> turns OFF cleanly
        val offCmds = sm.onGimbalStatus(connectedStatus(available = false), 800L)
        assertTrue(offCmds.isEmpty())
        assertEquals(ActiveTrackPhase.OFF, sm.uiState.phase)
    }

    @Test
    fun `detector init failure transitions to OFF with INIT_FAILED notice expiring after 3s`() {
        val sm = ActiveTrackStateMachine()
        sm.startInitializing(connectedStatus(), 0L)
        assertEquals(ActiveTrackPhase.INITIALIZING, sm.uiState.phase)

        val cmds = sm.onDetectorFailed(500L)
        assertTrue(cmds.isEmpty())
        assertEquals(ActiveTrackPhase.OFF, sm.uiState.phase)
        assertEquals(ActiveTrackNotice.INIT_FAILED, sm.uiState.notice)

        sm.onTick(3_499L)
        assertEquals(ActiveTrackNotice.INIT_FAILED, sm.uiState.notice)
        sm.onTick(3_500L)
        assertEquals(ActiveTrackNotice.NONE, sm.uiState.notice)
    }

    @Test
    fun `paused target expiration drops to SELECTING without arming auto-return and blocker suppresses 15s return`() {
        // Expired target while PAUSED drops to SELECTING without arming 15s auto-return
        val smPaused = ActiveTrackStateMachine()
        smPaused.startInitializing(connectedStatus(hasHome = true), 0L)
        smPaused.onDetectorReady(100L)
        smPaused.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        smPaused.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)
        smPaused.onGimbalStatus(connectedStatus(hasHome = true, asleep = true), 300L)
        assertEquals(ActiveTrackPhase.PAUSED, smPaused.uiState.phase)

        smPaused.onDetections(emptyList(), 0, 500L)
        smPaused.onDetections(emptyList(), 0, 4_000L)
        assertEquals(ActiveTrackPhase.SELECTING, smPaused.uiState.phase)
        smPaused.onGimbalStatus(connectedStatus(hasHome = true, asleep = false), 5_000L)
        assertTrue(smPaused.onTick(25_000L).isEmpty())

        // Blocker active at 15s deadline suppresses GoHome
        val smBlocked = ActiveTrackStateMachine()
        smBlocked.startInitializing(connectedStatus(hasHome = true), 0L)
        smBlocked.onDetectorReady(100L)
        smBlocked.onDetections(listOf(personAt(0.75f, 0.50f)), 0, 200L)
        smBlocked.onOverlayTap(0.75f, 0.50f, 0.02f, 0.02f, 250L)
        smBlocked.onDetections(emptyList(), 0, 1_000L)
        smBlocked.onTick(1_300L)
        smBlocked.onTick(4_000L)
        smBlocked.onGimbalStatus(connectedStatus(hasHome = true, busy = true), 15_000L)
        assertEquals(ActiveTrackPhase.SELECTING, smBlocked.uiState.phase)
        assertEquals(ActiveTrackPauseReason.BUSY, smBlocked.uiState.pauseReason)
        assertTrue(smBlocked.onTick(16_000L).isEmpty())
    }
}
