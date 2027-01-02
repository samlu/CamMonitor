package com.a0soft.gphone.camonitor.data.tracking

import com.a0soft.gphone.camonitor.data.model.ControlCommand

/**
 * Pure-Kotlin state machine governing ActiveTrack lifecycle, tap-to-track/untrack,
 * lost-target grace period, 15s auto-return (`GoHome` / `Recenter`), and gimbal blockers.
 */
class ActiveTrackStateMachine(
    private val tracker: ActiveTrackTracker = ActiveTrackTracker(),
    private val servo: ActiveTrackServoController = ActiveTrackServoController(),
    private val lostStopDelayMs: Long = DEFAULT_LOST_STOP_DELAY_MS,
    private val lostUntrackTimeoutMs: Long = DEFAULT_LOST_UNTRACK_TIMEOUT_MS,
    private val autoReturnAfterLossMs: Long = DEFAULT_AUTO_RETURN_AFTER_LOSS_MS,
    private val noticeDurationMs: Long = DEFAULT_NOTICE_DURATION_MS
) {
    var uiState: ActiveTrackUiState = ActiveTrackUiState()
        private set

    private var lastGimbalStatus: ControlCommand.GimbalStatus = ControlCommand.GimbalStatus(
        available = false,
        state = ControlCommand.GimbalStatus.STATE_UNAVAILABLE
    )
    private var lastTracks: List<TrackedObject> = emptyList()
    private var lostSinceMs: Long? = null
    private var lostStopSent = false
    private var autoReturnDeadlineMs: Long? = null
    private var noticeExpiresAtMs: Long? = null

    fun startInitializing(
        gimbalStatus: ControlCommand.GimbalStatus,
        nowMs: Long
    ): List<ActiveTrackCommand> {
        lastGimbalStatus = gimbalStatus
        if (!gimbalStatus.available) {
            return turnOff(sendStop = false)
        }
        tracker.reset()
        servo.reset()
        lastTracks = emptyList()
        clearLostAndReturnTimers()
        noticeExpiresAtMs = null
        uiState = ActiveTrackUiState(
            phase = ActiveTrackPhase.INITIALIZING,
            classFilter = uiState.classFilter
        )
        return emptyList()
    }

    fun onDetectorReady(nowMs: Long): List<ActiveTrackCommand> {
        if (uiState.phase != ActiveTrackPhase.INITIALIZING) return emptyList()
        val pauseReason = derivePauseReason(lastGimbalStatus)
        uiState = uiState.copy(
            phase = ActiveTrackPhase.SELECTING,
            visibleObjects = emptyList(),
            activeTrackId = null,
            activeLabel = null,
            pauseReason = pauseReason,
            notice = ActiveTrackNotice.NONE
        )
        noticeExpiresAtMs = null
        return emptyList()
    }

    fun onDetectorFailed(nowMs: Long): List<ActiveTrackCommand> {
        if (uiState.phase == ActiveTrackPhase.OFF) return emptyList()
        tracker.reset()
        servo.reset()
        lastTracks = emptyList()
        clearLostAndReturnTimers()
        uiState = uiState.copy(
            phase = ActiveTrackPhase.OFF,
            visibleObjects = emptyList(),
            activeTrackId = null,
            activeLabel = null,
            pauseReason = ActiveTrackPauseReason.NONE,
            notice = ActiveTrackNotice.INIT_FAILED
        )
        noticeExpiresAtMs = nowMs + noticeDurationMs
        return emptyList()
    }

    fun turnOff(sendStop: Boolean = true): List<ActiveTrackCommand> {
        val wasActive = uiState.phase != ActiveTrackPhase.OFF
        tracker.reset()
        servo.reset()
        lastTracks = emptyList()
        clearLostAndReturnTimers()
        noticeExpiresAtMs = null
        uiState = ActiveTrackUiState(
            phase = ActiveTrackPhase.OFF,
            classFilter = uiState.classFilter
        )
        return if (wasActive && sendStop) listOf(ActiveTrackCommand.Stop) else emptyList()
    }

    fun setClassFilter(filter: ActiveTrackClassFilter) {
        if (uiState.classFilter == filter) return
        val visible = if (uiState.phase == ActiveTrackPhase.SELECTING) {
            lastTracks.filter { filter.matches(it.label) }
        } else {
            uiState.visibleObjects
        }
        uiState = uiState.copy(classFilter = filter, visibleObjects = visible)
    }

    fun onGimbalStatus(
        status: ControlCommand.GimbalStatus,
        nowMs: Long
    ): List<ActiveTrackCommand> {
        lastGimbalStatus = status
        if (uiState.phase == ActiveTrackPhase.OFF) return emptyList()
        if (!status.available) {
            return turnOff(sendStop = false)
        }

        val blocker = derivePauseReason(status)
        val commands = ArrayList<ActiveTrackCommand>()

        when (uiState.phase) {
            ActiveTrackPhase.TRACKING, ActiveTrackPhase.LOST_GRACE -> {
                if (blocker != ActiveTrackPauseReason.NONE) {
                    servo.reset()
                    commands.add(ActiveTrackCommand.Stop)
                    uiState = uiState.copy(
                        phase = ActiveTrackPhase.PAUSED,
                        pauseReason = blocker
                    )
                }
            }
            ActiveTrackPhase.PAUSED -> {
                if (blocker == ActiveTrackPauseReason.NONE) {
                    servo.reset()
                    val nextPhase = when {
                        uiState.activeTrackId == null -> ActiveTrackPhase.SELECTING
                        lostSinceMs != null -> ActiveTrackPhase.LOST_GRACE
                        else -> ActiveTrackPhase.TRACKING
                    }
                    uiState = uiState.copy(
                        phase = nextPhase,
                        pauseReason = ActiveTrackPauseReason.NONE
                    )
                } else {
                    uiState = uiState.copy(pauseReason = blocker)
                }
            }
            ActiveTrackPhase.SELECTING -> {
                uiState = uiState.copy(pauseReason = blocker)
            }
            else -> Unit
        }

        commands.addAll(checkNoticeExpiry(nowMs))
        return commands
    }

    fun onDetections(
        detections: List<RawDetection>,
        userRotationDeg: Int,
        nowMs: Long
    ): List<ActiveTrackCommand> {
        val phase = uiState.phase
        if (phase == ActiveTrackPhase.OFF || phase == ActiveTrackPhase.INITIALIZING) {
            return emptyList()
        }

        val lockedId = uiState.activeTrackId
        lastTracks = tracker.update(
            detections = detections,
            nowMs = nowMs,
            filter = uiState.classFilter,
            lockedTrackId = lockedId
        )

        val commands = ArrayList<ActiveTrackCommand>()

        when (phase) {
            ActiveTrackPhase.SELECTING -> {
                val visible = lastTracks.filter { uiState.classFilter.matches(it.label) }
                uiState = uiState.copy(
                    visibleObjects = visible,
                    activeTrackId = null,
                    activeLabel = null
                )
                commands.addAll(onTick(nowMs))
            }

            ActiveTrackPhase.TRACKING -> {
                val locked = lockedId?.let { id -> lastTracks.firstOrNull { it.trackId == id } }
                if (locked != null && locked.lastSeenMs == nowMs) {
                    lostSinceMs = null
                    lostStopSent = false
                    uiState = uiState.copy(
                        visibleObjects = listOf(locked.copy(isLocked = true)),
                        activeLabel = locked.label
                    )
                    servo.computeCommand(locked.box, locked.label, userRotationDeg, nowMs)?.let {
                        commands.add(it)
                    }
                } else if (locked != null) {
                    lostSinceMs = lostSinceMs ?: nowMs
                    lostStopSent = false
                    uiState = uiState.copy(
                        phase = ActiveTrackPhase.LOST_GRACE,
                        visibleObjects = listOf(locked.copy(isLocked = true))
                    )
                    commands.addAll(onTick(nowMs))
                } else {
                    transitionToLostSelecting(lostStartMs = nowMs, nowMs = nowMs)
                    commands.add(ActiveTrackCommand.Stop)
                }
            }

            ActiveTrackPhase.LOST_GRACE -> {
                val locked = lockedId?.let { id -> lastTracks.firstOrNull { it.trackId == id } }
                if (locked != null && locked.lastSeenMs == nowMs) {
                    lostSinceMs = null
                    lostStopSent = false
                    autoReturnDeadlineMs = null
                    uiState = uiState.copy(
                        phase = ActiveTrackPhase.TRACKING,
                        visibleObjects = listOf(locked.copy(isLocked = true)),
                        activeLabel = locked.label,
                        notice = ActiveTrackNotice.NONE
                    )
                    noticeExpiresAtMs = null
                    servo.computeCommand(locked.box, locked.label, userRotationDeg, nowMs)?.let {
                        commands.add(it)
                    }
                } else {
                    if (locked != null) {
                        uiState = uiState.copy(visibleObjects = listOf(locked.copy(isLocked = true)))
                    }
                    commands.addAll(onTick(nowMs))
                }
            }

            ActiveTrackPhase.PAUSED -> {
                val locked = lockedId?.let { id -> lastTracks.firstOrNull { it.trackId == id } }
                if (locked != null) {
                    if (locked.lastSeenMs == nowMs) {
                        lostSinceMs = null
                    } else if (lostSinceMs == null) {
                        lostSinceMs = nowMs
                    }
                    uiState = uiState.copy(visibleObjects = listOf(locked.copy(isLocked = true)))
                } else if (lockedId != null) {
                    // While paused by a blocker, drop lost target to SELECTING without arming auto-return.
                    servo.reset()
                    clearLostAndReturnTimers()
                    uiState = uiState.copy(
                        phase = ActiveTrackPhase.SELECTING,
                        visibleObjects = lastTracks.filter { uiState.classFilter.matches(it.label) },
                        activeTrackId = null,
                        activeLabel = null
                    )
                } else {
                    uiState = uiState.copy(
                        visibleObjects = lastTracks.filter { uiState.classFilter.matches(it.label) }
                    )
                }
            }

            ActiveTrackPhase.OFF, ActiveTrackPhase.INITIALIZING -> Unit
        }

        commands.addAll(checkNoticeExpiry(nowMs))
        return commands
    }

    fun onTick(nowMs: Long): List<ActiveTrackCommand> {
        val commands = ArrayList<ActiveTrackCommand>()

        when (uiState.phase) {
            ActiveTrackPhase.LOST_GRACE -> {
                val lostStart = lostSinceMs ?: nowMs.also { lostSinceMs = it }
                val elapsed = nowMs - lostStart
                if (elapsed >= lostStopDelayMs && !lostStopSent) {
                    lostStopSent = true
                    servo.reset()
                    commands.add(ActiveTrackCommand.Stop)
                }
                if (elapsed >= lostUntrackTimeoutMs) {
                    val stopAlreadySent = lostStopSent
                    transitionToLostSelecting(lostStartMs = lostStart, nowMs = nowMs)
                    if (!stopAlreadySent) {
                        commands.add(ActiveTrackCommand.Stop)
                    }
                }
            }

            ActiveTrackPhase.SELECTING -> {
                val deadline = autoReturnDeadlineMs
                if (deadline != null && nowMs >= deadline) {
                    autoReturnDeadlineMs = null
                    if (derivePauseReason(lastGimbalStatus) == ActiveTrackPauseReason.NONE) {
                        if (lastGimbalStatus.hasHome) {
                            commands.add(ActiveTrackCommand.GoHome)
                            uiState = uiState.copy(notice = ActiveTrackNotice.RETURNING_HOME)
                        } else {
                            commands.add(ActiveTrackCommand.Recenter)
                            uiState = uiState.copy(notice = ActiveTrackNotice.RETURNING_CENTER)
                        }
                        noticeExpiresAtMs = nowMs + noticeDurationMs
                    }
                }
            }

            else -> Unit
        }

        commands.addAll(checkNoticeExpiry(nowMs))
        return commands
    }

    fun onOverlayTap(
        nx: Float,
        ny: Float,
        slopX: Float,
        slopY: Float,
        nowMs: Long
    ): Pair<Boolean, List<ActiveTrackCommand>> {
        return when (uiState.phase) {
            ActiveTrackPhase.SELECTING -> {
                val hit = tracker.hitTest(uiState.visibleObjects, nx, ny, slopX, slopY)
                    ?: return false to emptyList()
                clearLostAndReturnTimers()
                noticeExpiresAtMs = null
                servo.reset()
                val blocker = derivePauseReason(lastGimbalStatus)
                val nextPhase = if (blocker == ActiveTrackPauseReason.NONE) {
                    ActiveTrackPhase.TRACKING
                } else {
                    ActiveTrackPhase.PAUSED
                }
                uiState = uiState.copy(
                    phase = nextPhase,
                    visibleObjects = listOf(hit.copy(isLocked = true)),
                    activeTrackId = hit.trackId,
                    activeLabel = hit.label,
                    pauseReason = blocker,
                    notice = ActiveTrackNotice.NONE
                )
                true to emptyList()
            }

            ActiveTrackPhase.TRACKING, ActiveTrackPhase.LOST_GRACE, ActiveTrackPhase.PAUSED -> {
                val hit = tracker.hitTest(uiState.visibleObjects, nx, ny, slopX, slopY)
                    ?: return false to emptyList()
                if (hit.trackId != uiState.activeTrackId) {
                    return false to emptyList()
                }
                true to untrackManual()
            }

            else -> false to emptyList()
        }
    }

    /**
     * Manual untrack (tapping active box or status pill button).
     * Never arms the 15s lost-target auto-return timer.
     */
    fun untrackManual(): List<ActiveTrackCommand> {
        if (uiState.phase !in setOf(
                ActiveTrackPhase.TRACKING,
                ActiveTrackPhase.LOST_GRACE,
                ActiveTrackPhase.PAUSED
            )
        ) {
            return emptyList()
        }
        servo.reset()
        clearLostAndReturnTimers()
        noticeExpiresAtMs = null
        val visible = lastTracks
            .filter { uiState.classFilter.matches(it.label) }
            .map { it.copy(isLocked = false) }
        uiState = uiState.copy(
            phase = ActiveTrackPhase.SELECTING,
            visibleObjects = visible,
            activeTrackId = null,
            activeLabel = null,
            pauseReason = derivePauseReason(lastGimbalStatus),
            notice = ActiveTrackNotice.NONE
        )
        return listOf(ActiveTrackCommand.Stop)
    }

    private fun transitionToLostSelecting(lostStartMs: Long, nowMs: Long) {
        servo.reset()
        lostSinceMs = null
        lostStopSent = false
        autoReturnDeadlineMs = lostStartMs + autoReturnAfterLossMs
        val visible = lastTracks
            .filter {
                uiState.classFilter.matches(it.label) &&
                    nowMs - it.lastSeenMs <= tracker.unselectedPersistenceMs
            }
            .map { it.copy(isLocked = false) }
        uiState = uiState.copy(
            phase = ActiveTrackPhase.SELECTING,
            visibleObjects = visible,
            activeTrackId = null,
            activeLabel = null,
            pauseReason = derivePauseReason(lastGimbalStatus),
            notice = ActiveTrackNotice.TARGET_LOST
        )
        noticeExpiresAtMs = nowMs + noticeDurationMs
    }

    private fun clearLostAndReturnTimers() {
        lostSinceMs = null
        lostStopSent = false
        autoReturnDeadlineMs = null
    }

    private fun checkNoticeExpiry(nowMs: Long): List<ActiveTrackCommand> {
        val expires = noticeExpiresAtMs ?: return emptyList()
        if (nowMs >= expires && uiState.notice != ActiveTrackNotice.NONE) {
            noticeExpiresAtMs = null
            uiState = uiState.copy(notice = ActiveTrackNotice.NONE)
        }
        return emptyList()
    }

    private fun derivePauseReason(status: ControlCommand.GimbalStatus): ActiveTrackPauseReason {
        return when {
            status.state != ControlCommand.GimbalStatus.STATE_CONNECTED -> ActiveTrackPauseReason.OFFLINE
            status.asleep -> ActiveTrackPauseReason.ASLEEP
            status.handleActive -> ActiveTrackPauseReason.HANDLE_ACTIVE
            status.busy -> ActiveTrackPauseReason.BUSY
            else -> ActiveTrackPauseReason.NONE
        }
    }

    companion object {
        const val DEFAULT_LOST_STOP_DELAY_MS = 300L
        const val DEFAULT_LOST_UNTRACK_TIMEOUT_MS = 3_000L
        const val DEFAULT_AUTO_RETURN_AFTER_LOSS_MS = 15_000L
        const val DEFAULT_NOTICE_DURATION_MS = 3_000L
    }
}
