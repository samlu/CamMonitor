package com.a0soft.gphone.camonitor.data.tracking

import kotlin.math.hypot
import kotlin.math.max

/**
 * Pure-Kotlin multi-object tracker using IoU + centroid proximity matching,
 * damped linear velocity prediction, and EMA box smoothing.
 */
class ActiveTrackTracker(
    private val newCandidateMinScore: Float = DEFAULT_NEW_CANDIDATE_MIN_SCORE,
    private val lockedMinScore: Float = DEFAULT_LOCKED_MIN_SCORE,
    private val minMatchScore: Float = DEFAULT_MIN_MATCH_SCORE,
    private val boxSmoothingAlpha: Float = DEFAULT_BOX_SMOOTHING_ALPHA,
    private val velocitySmoothingAlpha: Float = DEFAULT_VELOCITY_SMOOTHING_ALPHA,
    internal val unselectedPersistenceMs: Long = DEFAULT_UNSELECTED_PERSISTENCE_MS,
    private val lockedGracePersistenceMs: Long = DEFAULT_LOCKED_GRACE_PERSISTENCE_MS
) {
    private var nextTrackId = 1
    private val tracks = LinkedHashMap<Int, TrackedObject>()

    fun update(
        detections: List<RawDetection>,
        nowMs: Long,
        filter: ActiveTrackClassFilter,
        lockedTrackId: Int?
    ): List<TrackedObject> {
        // Filter raw detections by class filter and score hysteresis.
        val validDetections = detections.filter { det ->
            val label = det.normalizedLabel
            if (!det.score.isFinite() || label.isEmpty()) return@filter false
            if (!det.box.left.isFinite() || !det.box.top.isFinite() ||
                !det.box.right.isFinite() || !det.box.bottom.isFinite()
            ) return@filter false
            if (det.box.area <= 0f) return@filter false
            val matchesFilter = filter.matches(label)
            val lockedTrack = lockedTrackId?.let { tracks[it] }
            val allowedForLock = lockedTrack != null && lockedTrack.label == label && det.score >= lockedMinScore
            (matchesFilter && det.score >= lockedMinScore) || allowedForLock
        }.map { it.copy(label = it.normalizedLabel, box = it.box.clamped()) }

        // Predict current positions for existing tracks.
        val predicted = HashMap<Int, NormalizedRect>(tracks.size)
        for ((id, track) in tracks) {
            val dtSec = ((nowMs - track.lastSeenMs) / 1000f).coerceIn(0f, 0.5f)
            val damping = if (dtSec > 0f) 0.7f else 0f
            val dx = track.velocityX * dtSec * damping
            val dy = track.velocityY * dtSec * damping
            predicted[id] = shiftAndClamp(track.box, dx, dy)
        }

        // Build all candidate (trackId, detIndex, score) pairs for same-label matching.
        data class MatchCandidate(val trackId: Int, val detIndex: Int, val score: Float)
        val candidates = ArrayList<MatchCandidate>()
        for ((id, track) in tracks) {
            val predBox = predicted[id] ?: track.box
            val minScoreForTrack = if (id == lockedTrackId) lockedMinScore else newCandidateMinScore
            validDetections.forEachIndexed { detIdx, det ->
                if (det.label != track.label) return@forEachIndexed
                if (det.score < minScoreForTrack) return@forEachIndexed
                val iou = predBox.iou(det.box)
                val centerDist = hypot(
                    predBox.centerX - det.box.centerX,
                    predBox.centerY - det.box.centerY
                )
                val distScore = max(0f, 1f - centerDist / CENTER_DIST_NORMALIZER)
                val combined = IOU_WEIGHT * iou + DIST_WEIGHT * distScore
                if (combined >= minMatchScore) {
                    candidates.add(MatchCandidate(id, detIdx, combined))
                }
            }
        }

        candidates.sortByDescending { it.score }

        val matchedTrackIds = HashSet<Int>()
        val matchedDetIndices = HashSet<Int>()

        for (candidate in candidates) {
            if (candidate.trackId in matchedTrackIds || candidate.detIndex in matchedDetIndices) {
                continue
            }
            matchedTrackIds.add(candidate.trackId)
            matchedDetIndices.add(candidate.detIndex)

            val prev = tracks[candidate.trackId] ?: continue
            val det = validDetections[candidate.detIndex]
            val dtSec = (nowMs - prev.lastSeenMs) / 1000f

            val smoothedBox = NormalizedRect(
                left = lerp(prev.box.left, det.box.left, boxSmoothingAlpha),
                top = lerp(prev.box.top, det.box.top, boxSmoothingAlpha),
                right = lerp(prev.box.right, det.box.right, boxSmoothingAlpha),
                bottom = lerp(prev.box.bottom, det.box.bottom, boxSmoothingAlpha)
            ).clamped()

            val (vx, vy) = if (dtSec > 0f && dtSec <= 1.0f) {
                val instVx = ((smoothedBox.centerX - prev.box.centerX) / dtSec).coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
                val instVy = ((smoothedBox.centerY - prev.box.centerY) / dtSec).coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
                lerp(prev.velocityX, instVx, velocitySmoothingAlpha) to
                    lerp(prev.velocityY, instVy, velocitySmoothingAlpha)
            } else {
                0f to 0f
            }

            tracks[candidate.trackId] = prev.copy(
                score = det.score,
                box = smoothedBox,
                velocityX = vx,
                velocityY = vy,
                lastSeenMs = nowMs,
                isLocked = candidate.trackId == lockedTrackId
            )
        }

        // Update unmatched tracks: prune expired, refresh isLocked flag.
        val iterator = tracks.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val track = entry.value
            val isLocked = track.trackId == lockedTrackId
            if (track.trackId !in matchedTrackIds) {
                val ageMs = nowMs - track.lastSeenMs
                val maxAge = if (isLocked) lockedGracePersistenceMs else unselectedPersistenceMs
                if (ageMs > maxAge) {
                    iterator.remove()
                    continue
                }
                entry.setValue(track.copy(isLocked = isLocked))
            }
        }

        // Spawn new tracks for unmatched detections passing newCandidateMinScore and class filter.
        validDetections.forEachIndexed { detIdx, det ->
            if (detIdx in matchedDetIndices) return@forEachIndexed
            if (det.score < newCandidateMinScore) return@forEachIndexed
            if (!filter.matches(det.label)) return@forEachIndexed
            val id = nextTrackId++
            tracks[id] = TrackedObject(
                trackId = id,
                label = det.label,
                score = det.score,
                box = det.box,
                velocityX = 0f,
                velocityY = 0f,
                lastSeenMs = nowMs,
                isLocked = id == lockedTrackId
            )
        }

        return tracks.values.toList()
    }

    fun getTrack(trackId: Int): TrackedObject? = tracks[trackId]

    fun hitTest(
        visibleTracks: List<TrackedObject>,
        nx: Float,
        ny: Float,
        slopX: Float,
        slopY: Float
    ): TrackedObject? {
        if (!nx.isFinite() || !ny.isFinite()) return null
        return visibleTracks
            .filter { it.box.containsWithSlop(nx, ny, slopX, slopY) }
            .minWithOrNull(
                compareBy<TrackedObject> { it.box.area }
                    .thenBy { hypot(it.box.centerX - nx, it.box.centerY - ny) }
            )
    }

    fun reset() {
        tracks.clear()
        nextTrackId = 1
    }

    private fun shiftAndClamp(box: NormalizedRect, dx: Float, dy: Float): NormalizedRect {
        return NormalizedRect(
            left = box.left + dx,
            top = box.top + dy,
            right = box.right + dx,
            bottom = box.bottom + dy
        ).clamped()
    }

    private fun lerp(a: Float, b: Float, alpha: Float): Float = a + (b - a) * alpha

    companion object {
        const val DEFAULT_NEW_CANDIDATE_MIN_SCORE = 0.42f
        const val DEFAULT_LOCKED_MIN_SCORE = 0.30f
        const val DEFAULT_MIN_MATCH_SCORE = 0.22f
        const val DEFAULT_BOX_SMOOTHING_ALPHA = 0.50f
        const val DEFAULT_VELOCITY_SMOOTHING_ALPHA = 0.40f
        const val DEFAULT_UNSELECTED_PERSISTENCE_MS = 400L
        const val DEFAULT_LOCKED_GRACE_PERSISTENCE_MS = 3_000L

        private const val IOU_WEIGHT = 0.65f
        private const val DIST_WEIGHT = 0.35f
        private const val CENTER_DIST_NORMALIZER = 0.35f
        private const val MAX_VELOCITY = 2.0f
    }
}
