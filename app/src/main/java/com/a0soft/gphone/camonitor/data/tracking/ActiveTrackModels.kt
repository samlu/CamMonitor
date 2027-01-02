package com.a0soft.gphone.camonitor.data.tracking

import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset

/**
 * Axis-aligned bounding box normalized to `[0f, 1f]` in the displayed (upright) video frame.
 */
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val area: Float get() = width * height
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f

    fun clamped(): NormalizedRect {
        val l = left.coerceIn(0f, 1f)
        val t = top.coerceIn(0f, 1f)
        val r = right.coerceIn(l, 1f)
        val b = bottom.coerceIn(t, 1f)
        return NormalizedRect(l, t, r, b)
    }

    fun iou(other: NormalizedRect): Float {
        val il = maxOf(left, other.left)
        val it = maxOf(top, other.top)
        val ir = minOf(right, other.right)
        val ib = minOf(bottom, other.bottom)
        val interW = (ir - il).coerceAtLeast(0f)
        val interH = (ib - it).coerceAtLeast(0f)
        val interArea = interW * interH
        if (interArea <= 0f) return 0f
        val unionArea = area + other.area - interArea
        return if (unionArea <= 0f) 0f else (interArea / unionArea).coerceIn(0f, 1f)
    }

    fun containsWithSlop(x: Float, y: Float, slopX: Float, slopY: Float): Boolean {
        val sx = slopX.coerceAtLeast(0f)
        val sy = slopY.coerceAtLeast(0f)
        return x >= (left - sx) && x <= (right + sx) && y >= (top - sy) && y <= (bottom + sy)
    }
}

/**
 * Single object detection returned by the ML detector backend.
 */
data class RawDetection(
    val label: String,
    val score: Float,
    val box: NormalizedRect
) {
    val normalizedLabel: String = label.trim().lowercase()
}

/**
 * Tracked object with persistent [trackId] maintained across frames.
 */
data class TrackedObject(
    val trackId: Int,
    val label: String,
    val score: Float,
    val box: NormalizedRect,
    val velocityX: Float,
    val velocityY: Float,
    val lastSeenMs: Long,
    val isLocked: Boolean = false
)

enum class ActiveTrackClassFilter {
    SUBJECTS_ONLY,
    ALL_OBJECTS;

    fun matches(label: String): Boolean {
        val normalized = label.trim().lowercase()
        return when (this) {
            SUBJECTS_ONLY -> normalized in SUBJECT_LABELS
            ALL_OBJECTS -> normalized.isNotEmpty()
        }
    }

    companion object {
        val SUBJECT_LABELS: Set<String> = setOf(
            "person",
            "dog",
            "cat",
            "bird",
            "horse",
            "sheep",
            "cow",
            "elephant",
            "bear",
            "zebra",
            "giraffe"
        )
    }
}

enum class ActiveTrackPhase {
    OFF,
    INITIALIZING,
    SELECTING,
    TRACKING,
    LOST_GRACE,
    PAUSED
}

enum class ActiveTrackPauseReason {
    NONE,
    HANDLE_ACTIVE,
    BUSY,
    ASLEEP,
    OFFLINE
}

enum class ActiveTrackNotice {
    NONE,
    TARGET_LOST,
    RETURNING_HOME,
    RETURNING_CENTER,
    INIT_FAILED
}

data class ActiveTrackUiState(
    val phase: ActiveTrackPhase = ActiveTrackPhase.OFF,
    val classFilter: ActiveTrackClassFilter = ActiveTrackClassFilter.SUBJECTS_ONLY,
    val visibleObjects: List<TrackedObject> = emptyList(),
    val activeTrackId: Int? = null,
    val activeLabel: String? = null,
    val pauseReason: ActiveTrackPauseReason = ActiveTrackPauseReason.NONE,
    val notice: ActiveTrackNotice = ActiveTrackNotice.NONE
) {
    val isEnabled: Boolean get() = phase != ActiveTrackPhase.OFF
}

sealed interface ActiveTrackCommand {
    data class Move(
        val yaw: Float,
        val pitch: Float,
        val speed: GimbalSpeedPreset
    ) : ActiveTrackCommand

    data object Stop : ActiveTrackCommand
    data object GoHome : ActiveTrackCommand
    data object Recenter : ActiveTrackCommand
}
