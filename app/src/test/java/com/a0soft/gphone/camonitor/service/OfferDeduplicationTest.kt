package com.a0soft.gphone.camonitor.service

import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfferDeduplicationTest {

    private val sidA = "1111111111111111"
    private val sidB = "2222222222222222"

    @Test
    fun identicalOfferWithSameSidWhileInFlightIsIgnored() {
        val tracker = OfferDeduplicationTracker(dedupWindowMs = 15_000L)
        val (action1, session1) = tracker.evaluate(
            senderId = "viewer-1",
            offerSdp = "v=0\r\noffer-A",
            sid = sidA,
            nowMs = 1_000L,
            isPeerAlive = false
        )
        assertEquals(OfferDedupAction.CREATE_NEW_PEER, action1)
        assertNull(session1.answer)

        val (action2, session2) = tracker.evaluate(
            senderId = "viewer-1",
            offerSdp = "v=0\r\noffer-A",
            sid = sidA,
            nowMs = 4_000L,
            isPeerAlive = true
        )
        assertEquals(OfferDedupAction.IGNORE_IN_FLIGHT, action2)
        assertEquals(session1, session2)
    }

    @Test
    fun identicalOfferAfterAnswerReadyResendsCachedAnswerAndCapsCandidatesAt200() {
        val tracker = OfferDeduplicationTracker(dedupWindowMs = 15_000L)
        val (_, session1) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidA, 1_000L, isPeerAlive = false)

        val answer = SignalingMessage.Answer(sdp = "v=0\r\nanswer-A", sid = sidA, cameraName = "4F", fps = 15)
        tracker.recordAnswer("viewer-1", session1, answer)
        for (i in 0 until ProtocolV2.MAX_ICE_CANDIDATES_PER_PEER + 20) {
            tracker.recordLocalCandidate(
                "viewer-1",
                session1,
                SignalingMessage.IceCandidate("0", 0, "candidate:$i", sid = sidA)
            )
        }

        val (action2, session2) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidA, 4_500L, isPeerAlive = true)
        assertEquals(OfferDedupAction.RESEND_CACHED_ANSWER, action2)
        assertEquals(answer, session2.answer)
        assertEquals(ProtocolV2.MAX_ICE_CANDIDATES_PER_PEER, session2.localIceCandidates.size)
    }

    @Test
    fun newSidOrNewSdpOrDeadPeerOrExpiredWindowCreatesFreshPeerAndIgnoresStaleCallbacks() {
        val tracker = OfferDeduplicationTracker(dedupWindowMs = 15_000L)
        val (_, session1) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidA, 1_000L, isPeerAlive = false)

        // Same SDP but new sid -> creates new peer
        val (actionDiffSid, session2) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidB, 2_000L, isPeerAlive = true)
        assertEquals(OfferDedupAction.CREATE_NEW_PEER, actionDiffSid)
        assertEquals(sidB, tracker.activeSessionId("viewer-1"))

        // Stale async callback from session1 must NOT overwrite session2
        val staleAnswer = SignalingMessage.Answer(sdp = "v=0\r\nstale", sid = sidA, cameraName = "4F", fps = 15)
        tracker.recordAnswer("viewer-1", session1, staleAnswer)
        assertNull(session2.answer)

        // Same SDP + sid after peer died -> creates new peer
        val (actionDead, _) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidB, 3_000L, isPeerAlive = false)
        assertEquals(OfferDedupAction.CREATE_NEW_PEER, actionDead)

        // Same SDP + sid after dedup window expired -> creates new peer
        val (actionExpired, _) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidB, 20_000L, isPeerAlive = true)
        assertEquals(OfferDedupAction.CREATE_NEW_PEER, actionExpired)
    }

    @Test
    fun staleSessionClearPeerDoesNotWipeNewerSession() {
        val tracker = OfferDeduplicationTracker(dedupWindowMs = 15_000L)
        val (_, session1) = tracker.evaluate("viewer-1", "v=0\r\noffer-A", sidA, 1_000L, isPeerAlive = false)
        val (_, session2) = tracker.evaluate("viewer-1", "v=0\r\noffer-B", sidB, 2_000L, isPeerAlive = true)

        // Late failure callback from replaced pc1 must NOT wipe pc2's active session
        tracker.clearPeer("viewer-1", session1)
        assertEquals(sidB, tracker.activeSessionId("viewer-1"))

        // Current session's own failure cleanly clears the entry
        tracker.clearPeer("viewer-1", session2)
        assertNull(tracker.activeSessionId("viewer-1"))
    }
}
