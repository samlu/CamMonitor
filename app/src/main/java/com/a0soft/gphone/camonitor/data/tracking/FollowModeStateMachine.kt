package com.a0soft.gphone.camonitor.data.tracking

import com.a0soft.gphone.camonitor.data.model.ControlCommand

/**
 * Pure-Kotlin state machine governing FollowMode lifecycle, tap-to-track/untrack,
 * lost-target grace period, 15s auto-return (`GoHome` / `Recenter`), and gimbal blockers.
 */
class FollowModeStateMachine(
    private val tracker: FollowModeTracker = FollowModeTracker(),
    private val servo: FollowModeServoController = FollowModeServoController(),
    private val lostStopDelayMs: Long = DEFAULT_LOST_STOP_DELAY_MS,
    private val lostUntrackTimeoutMs: Long = DEFAULT_LOST_UNTRACK_TIMEOUT_MS,
    private val autoReturnAfterLossMs: Long = DEFAULT_AUTO_RETURN_AFTER_LOSS_MS,
    private val noticeDurationMs: Long = DEFAULT_NOTICE_DURATION_MS
) {
    var uiState: FollowModeUiState = FollowModeUiState()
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
    ): List<FollowModeCommand> {
        lastGimbalStatus = gimbalStatus
        if (!gimbalStatus.available) {
            return turnOff(sendStop = false)
        }
        tracker.reset()
        servo.reset()
        lastTracks = emptyList()
        clearLostAndReturnTimers()
        noticeExpiresAtMs = null
        uiState = FollowModeUiState(
            phase = FollowModePhase.INITIALIZING,
            classFilter = uiState.classFilter
        )
        return emptyList()
    }

    fun onDetectorReady(nowMs: Long): List<FollowModeCommand> {
        if (uiState.phase != FollowModePhase.INITIALIZING) return emptyList()
        val pauseReason = derivePauseReason(lastGimbalStatus)
        uiState = uiState.copy(
            phase = FollowModePhase.SELECTING,
            visibleObjects = emptyList(),
            followModeId = null,
            activeLabel = null,
            pauseReason = pauseReason,
            notice = FollowModeNotice.NONE
        )
        noticeExpiresAtMs = null
        return emptyList()
    }

    fun onDetectorFailed(nowMs: Long): List<FollowModeCommand> {
        if (uiState.phase == FollowModePhase.OFF) return emptyList()
        tracker.reset()
        servo.reset()
        lastTracks = emptyList()
        clearLostAndReturnTimers()
        uiState = uiState.copy(
            phase = FollowModePhase.OFF,
            visibleObjects = emptyList(),
            followModeId = null,
            activeLabel = null,
            pauseReason = FollowModePauseReason.NONE,
            notice = FollowModeNotice.INIT_FAILED
        )
        noticeExpiresAtMs = nowMs + noticeDurationMs
        return emptyList()
    }

    fun turnOff(sendStop: Boolean = true): List<FollowModeCommand> {
        val wasActive = uiState.phase != FollowModePhase.OFF
        tracker.reset()
        servo.reset()
        lastTracks = emptyList()
        clearLostAndReturnTimers()
        noticeExpiresAtMs = null
        uiState = FollowModeUiState(
            phase = FollowModePhase.OFF,
            classFilter = uiState.classFilter
        )
        return if (wasActive && sendStop) listOf(FollowModeCommand.Stop) else emptyList()
    }

    fun setClassFilter(filter: FollowModeClassFilter) {
        if (uiState.classFilter == filter) return
        val visible = if (uiState.phase == FollowModePhase.SELECTING) {
            lastTracks.filter { filter.matches(it.label) }
        } else {
            uiState.visibleObjects
        }
        uiState = uiState.copy(classFilter = filter, visibleObjects = visible)
    }

    fun onGimbalStatus(
        status: ControlCommand.GimbalStatus,
        nowMs: Long
    ): List<FollowModeCommand> {
        lastGimbalStatus = status
        if (uiState.phase == FollowModePhase.OFF) return emptyList()
        if (!status.available) {
            return turnOff(sendStop = false)
        }

        val blocker = derivePauseReason(status)
        val commands = ArrayList<FollowModeCommand>()

        when (uiState.phase) {
            FollowModePhase.TRACKING, FollowModePhase.LOST_GRACE -> {
                if (blocker != FollowModePauseReason.NONE) {
                    servo.reset()
                    commands.add(FollowModeCommand.Stop)
                    uiState = uiState.copy(
                        phase = FollowModePhase.PAUSED,
                        pauseReason = blocker
                    )
                }
            }
            FollowModePhase.PAUSED -> {
                if (blocker == FollowModePauseReason.NONE) {
                    servo.reset()
                    val nextPhase = when {
                        uiState.followModeId == null -> FollowModePhase.SELECTING
                        lostSinceMs != null -> FollowModePhase.LOST_GRACE
                        else -> FollowModePhase.TRACKING
                    }
                    uiState = uiState.copy(
                        phase = nextPhase,
                        pauseReason = FollowModePauseReason.NONE
                    )
                } else {
                    uiState = uiState.copy(pauseReason = blocker)
                }
            }
            FollowModePhase.SELECTING -> {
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
    ): List<FollowModeCommand> {
        val phase = uiState.phase
        if (phase == FollowModePhase.OFF || phase == FollowModePhase.INITIALIZING) {
            return emptyList()
        }

        val lockedId = uiState.followModeId
        lastTracks = tracker.update(
            detections = detections,
            nowMs = nowMs,
            filter = uiState.classFilter,
            lockedTrackId = lockedId
        )

        val commands = ArrayList<FollowModeCommand>()

        when (phase) {
            FollowModePhase.SELECTING -> {
                val visible = lastTracks.filter { uiState.classFilter.matches(it.label) }
                uiState = uiState.copy(
                    visibleObjects = visible,
                    followModeId = null,
                    activeLabel = null
                )
                commands.addAll(onTick(nowMs))
            }

            FollowModePhase.TRACKING -> {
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
                        phase = FollowModePhase.LOST_GRACE,
                        visibleObjects = listOf(locked.copy(isLocked = true))
                    )
                    commands.addAll(onTick(nowMs))
                } else {
                    transitionToLostSelecting(lostStartMs = nowMs, nowMs = nowMs)
                    commands.add(FollowModeCommand.Stop)
                }
            }

            FollowModePhase.LOST_GRACE -> {
                val locked = lockedId?.let { id -> lastTracks.firstOrNull { it.trackId == id } }
                if (locked != null && locked.lastSeenMs == nowMs) {
                    lostSinceMs = null
                    lostStopSent = false
                    autoReturnDeadlineMs = null
                    uiState = uiState.copy(
                        phase = FollowModePhase.TRACKING,
                        visibleObjects = listOf(locked.copy(isLocked = true)),
                        activeLabel = locked.label,
                        notice = FollowModeNotice.NONE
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

            FollowModePhase.PAUSED -> {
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
                        phase = FollowModePhase.SELECTING,
                        visibleObjects = lastTracks.filter { uiState.classFilter.matches(it.label) },
                        followModeId = null,
                        activeLabel = null
                    )
                } else {
                    uiState = uiState.copy(
                        visibleObjects = lastTracks.filter { uiState.classFilter.matches(it.label) }
                    )
                }
            }

            FollowModePhase.OFF, FollowModePhase.INITIALIZING -> Unit
        }

        commands.addAll(checkNoticeExpiry(nowMs))
        return commands
    }

    fun onTick(nowMs: Long): List<FollowModeCommand> {
        val commands = ArrayList<FollowModeCommand>()

        when (uiState.phase) {
            FollowModePhase.LOST_GRACE -> {
                val lostStart = lostSinceMs ?: nowMs.also { lostSinceMs = it }
                val elapsed = nowMs - lostStart
                if (elapsed >= lostStopDelayMs && !lostStopSent) {
                    lostStopSent = true
                    servo.reset()
                    commands.add(FollowModeCommand.Stop)
                }
                if (elapsed >= lostUntrackTimeoutMs) {
                    val stopAlreadySent = lostStopSent
                    transitionToLostSelecting(lostStartMs = lostStart, nowMs = nowMs)
                    if (!stopAlreadySent) {
                        commands.add(FollowModeCommand.Stop)
                    }
                }
            }

            FollowModePhase.SELECTING -> {
                val deadline = autoReturnDeadlineMs
                if (deadline != null && nowMs >= deadline) {
                    autoReturnDeadlineMs = null
                    if (derivePauseReason(lastGimbalStatus) == FollowModePauseReason.NONE) {
                        if (lastGimbalStatus.hasHome) {
                            commands.add(FollowModeCommand.GoHome)
                            uiState = uiState.copy(notice = FollowModeNotice.RETURNING_HOME)
                        } else {
                            commands.add(FollowModeCommand.Recenter)
                            uiState = uiState.copy(notice = FollowModeNotice.RETURNING_CENTER)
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
    ): Pair<Boolean, List<FollowModeCommand>> {
        return when (uiState.phase) {
            FollowModePhase.SELECTING -> {
                val hit = tracker.hitTest(uiState.visibleObjects, nx, ny, slopX, slopY)
                    ?: return false to emptyList()
                clearLostAndReturnTimers()
                noticeExpiresAtMs = null
                servo.reset()
                val blocker = derivePauseReason(lastGimbalStatus)
                val nextPhase = if (blocker == FollowModePauseReason.NONE) {
                    FollowModePhase.TRACKING
                } else {
                    FollowModePhase.PAUSED
                }
                uiState = uiState.copy(
                    phase = nextPhase,
                    visibleObjects = listOf(hit.copy(isLocked = true)),
                    followModeId = hit.trackId,
                    activeLabel = hit.label,
                    pauseReason = blocker,
                    notice = FollowModeNotice.NONE
                )
                true to emptyList()
            }

            FollowModePhase.TRACKING, FollowModePhase.LOST_GRACE, FollowModePhase.PAUSED -> {
                val hit = tracker.hitTest(uiState.visibleObjects, nx, ny, slopX, slopY)
                    ?: return false to emptyList()
                if (hit.trackId != uiState.followModeId) {
                    return false to emptyList()
                }
                true to untrackManual(nowMs)
            }

            else -> false to emptyList()
        }
    }

    /**
     * Manual untrack (tapping active box or status pill button).
     * Never arms the 15s lost-target auto-return timer.
     */
    fun untrackManual(nowMs: Long? = null): List<FollowModeCommand> {
        if (uiState.phase !in setOf(
                FollowModePhase.TRACKING,
                FollowModePhase.LOST_GRACE,
                FollowModePhase.PAUSED
            )
        ) {
            return emptyList()
        }
        servo.reset()
        clearLostAndReturnTimers()
        noticeExpiresAtMs = null
        val visible = lastTracks
            .filter {
                uiState.classFilter.matches(it.label) &&
                    (nowMs == null || nowMs - it.lastSeenMs <= tracker.unselectedPersistenceMs)
            }
            .map { it.copy(isLocked = false) }
        uiState = uiState.copy(
            phase = FollowModePhase.SELECTING,
            visibleObjects = visible,
            followModeId = null,
            activeLabel = null,
            pauseReason = derivePauseReason(lastGimbalStatus),
            notice = FollowModeNotice.NONE
        )
        return listOf(FollowModeCommand.Stop)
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
            phase = FollowModePhase.SELECTING,
            visibleObjects = visible,
            followModeId = null,
            activeLabel = null,
            pauseReason = derivePauseReason(lastGimbalStatus),
            notice = FollowModeNotice.TARGET_LOST
        )
        noticeExpiresAtMs = nowMs + noticeDurationMs
    }

    private fun clearLostAndReturnTimers() {
        lostSinceMs = null
        lostStopSent = false
        autoReturnDeadlineMs = null
    }

    private fun checkNoticeExpiry(nowMs: Long): List<FollowModeCommand> {
        val expires = noticeExpiresAtMs ?: return emptyList()
        if (nowMs >= expires && uiState.notice != FollowModeNotice.NONE) {
            noticeExpiresAtMs = null
            uiState = uiState.copy(notice = FollowModeNotice.NONE)
        }
        return emptyList()
    }

    private fun derivePauseReason(status: ControlCommand.GimbalStatus): FollowModePauseReason {
        return when {
            status.state != ControlCommand.GimbalStatus.STATE_CONNECTED -> FollowModePauseReason.OFFLINE
            status.asleep -> FollowModePauseReason.ASLEEP
            status.handleActive -> FollowModePauseReason.HANDLE_ACTIVE
            status.busy -> FollowModePauseReason.BUSY
            else -> FollowModePauseReason.NONE
        }
    }

    companion object {
        const val DEFAULT_LOST_STOP_DELAY_MS = 300L
        const val DEFAULT_LOST_UNTRACK_TIMEOUT_MS = 3_000L
        const val DEFAULT_AUTO_RETURN_AFTER_LOSS_MS = 15_000L
        const val DEFAULT_NOTICE_DURATION_MS = 3_000L
    }
}
