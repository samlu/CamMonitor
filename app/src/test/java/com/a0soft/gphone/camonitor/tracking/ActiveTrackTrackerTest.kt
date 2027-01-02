package com.a0soft.gphone.camonitor.tracking

import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackClassFilter
import com.a0soft.gphone.camonitor.data.tracking.ActiveTrackTracker
import com.a0soft.gphone.camonitor.data.tracking.NormalizedRect
import com.a0soft.gphone.camonitor.data.tracking.RawDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveTrackTrackerTest {

    @Test
    fun `maintains stable trackId across small motion and applies EMA smoothing`() {
        val tracker = ActiveTrackTracker(boxSmoothingAlpha = 0.5f)
        val first = tracker.update(
            detections = listOf(
                RawDetection("person", 0.90f, NormalizedRect(0.20f, 0.20f, 0.40f, 0.60f))
            ),
            nowMs = 1_000L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )
        assertEquals(1, first.size)
        val trackId = first[0].trackId

        val second = tracker.update(
            detections = listOf(
                RawDetection("person", 0.88f, NormalizedRect(0.24f, 0.20f, 0.44f, 0.60f))
            ),
            nowMs = 1_125L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = trackId
        )
        assertEquals(1, second.size)
        assertEquals(trackId, second[0].trackId)
        assertEquals(0.22f, second[0].box.left, 0.001f)
        assertEquals(0.42f, second[0].box.right, 0.001f)
        assertTrue(second[0].velocityX > 0f)
    }

    @Test
    fun `does not match detections with different labels`() {
        val tracker = ActiveTrackTracker()
        val first = tracker.update(
            detections = listOf(
                RawDetection("person", 0.90f, NormalizedRect(0.20f, 0.20f, 0.40f, 0.60f))
            ),
            nowMs = 1_000L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )
        val personId = first[0].trackId

        val second = tracker.update(
            detections = listOf(
                RawDetection("dog", 0.85f, NormalizedRect(0.20f, 0.20f, 0.40f, 0.60f))
            ),
            nowMs = 1_125L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )
        val dog = second.firstOrNull { it.label == "dog" }
        assertNotNull(dog)
        assertNotEquals(personId, dog!!.trackId)
    }

    @Test
    fun `filters furniture in SUBJECTS_ONLY and includes it in ALL_OBJECTS`() {
        val tracker = ActiveTrackTracker()
        val raw = listOf(
            RawDetection("chair", 0.92f, NormalizedRect(0.10f, 0.30f, 0.30f, 0.70f)),
            RawDetection("cat", 0.85f, NormalizedRect(0.50f, 0.40f, 0.70f, 0.60f))
        )

        val subjects = tracker.update(raw, 1_000L, ActiveTrackClassFilter.SUBJECTS_ONLY, null)
        assertEquals(1, subjects.size)
        assertEquals("cat", subjects[0].label)

        val all = tracker.update(raw, 1_125L, ActiveTrackClassFilter.ALL_OBJECTS, null)
        assertEquals(2, all.size)
        assertTrue(all.any { it.label == "chair" })
    }

    @Test
    fun `unselected track lingers for 400ms then expires`() {
        val tracker = ActiveTrackTracker(unselectedPersistenceMs = 400L)
        val first = tracker.update(
            detections = listOf(RawDetection("dog", 0.80f, NormalizedRect(0.3f, 0.3f, 0.5f, 0.5f))),
            nowMs = 1_000L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )
        assertEquals(1, first.size)

        val lingering = tracker.update(emptyList(), 1_350L, ActiveTrackClassFilter.SUBJECTS_ONLY, null)
        assertEquals(1, lingering.size)

        val expired = tracker.update(emptyList(), 1_450L, ActiveTrackClassFilter.SUBJECTS_ONLY, null)
        assertTrue(expired.isEmpty())
    }

    @Test
    fun `locked target continues with lower score hysteresis`() {
        val tracker = ActiveTrackTracker(newCandidateMinScore = 0.42f, lockedMinScore = 0.30f)
        val lowCandidate = tracker.update(
            detections = listOf(RawDetection("person", 0.35f, NormalizedRect(0.2f, 0.2f, 0.4f, 0.6f))),
            nowMs = 1_000L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )
        assertTrue(lowCandidate.isEmpty())

        val initial = tracker.update(
            detections = listOf(RawDetection("person", 0.80f, NormalizedRect(0.2f, 0.2f, 0.4f, 0.6f))),
            nowMs = 1_100L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )
        val id = initial[0].trackId

        val continued = tracker.update(
            detections = listOf(RawDetection("person", 0.35f, NormalizedRect(0.21f, 0.2f, 0.41f, 0.6f))),
            nowMs = 1_225L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = id
        )
        assertEquals(1, continued.size)
        assertEquals(id, continued[0].trackId)
        assertEquals(1_225L, continued[0].lastSeenMs)
    }

    @Test
    fun `hitTest prefers smallest overlapping box and honors tap slop`() {
        val tracker = ActiveTrackTracker()
        val tracks = tracker.update(
            detections = listOf(
                RawDetection("person", 0.90f, NormalizedRect(0.20f, 0.10f, 0.80f, 0.90f)),
                RawDetection("dog", 0.85f, NormalizedRect(0.40f, 0.50f, 0.60f, 0.70f))
            ),
            nowMs = 1_000L,
            filter = ActiveTrackClassFilter.SUBJECTS_ONLY,
            lockedTrackId = null
        )

        val overlapHit = tracker.hitTest(tracks, nx = 0.50f, ny = 0.60f, slopX = 0.02f, slopY = 0.02f)
        assertEquals("dog", overlapHit?.label)

        val slopHit = tracker.hitTest(tracks, nx = 0.39f, ny = 0.55f, slopX = 0.02f, slopY = 0.02f)
        assertEquals("dog", slopHit?.label)

        val miss = tracker.hitTest(tracks, nx = 0.05f, ny = 0.05f, slopX = 0.02f, slopY = 0.02f)
        assertNull(miss)
    }
}
