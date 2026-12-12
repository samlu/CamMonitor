package com.a0soft.gphone.camonitor.security

import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.PeerRateLimiter
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

class ProofOfPossessionTest {

    private fun generateEcKeyPair(): java.security.KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    @Test
    fun testV2PairRequestProofOfPossessionValidSignatureAccepted() {
        val viewerKeyPair = generateEcKeyPair()
        val viewerDeviceId = "viewer-1234"
        val cameraDeviceId = "camera-5678"
        val timestamp = 1_764_000_000_000L
        val nonce = CryptoUtils.generateNonce()
        val otpReqKey = CryptoUtils.deriveOtpReqKey(CryptoUtils.generateOtp())
        val aad = ProtocolV2.buildPairReqAad(cameraDeviceId, timestamp, nonce)
        val (ct, iv, tag) = CryptoUtils.encryptAesGcm(
            SignalingMessage.PairRequest(viewerDeviceId, "Viewer", CryptoUtils.publicKeyToBase64(viewerKeyPair.public))
                .toJson().toByteArray(Charsets.UTF_8),
            otpReqKey,
            aad
        )

        val sigInput = ProtocolV2.buildPairReqSigInput(viewerDeviceId, cameraDeviceId, timestamp, nonce, iv, ct, tag)
        val signature = CryptoUtils.sign(sigInput, viewerKeyPair.private)

        assertTrue(
            "Legitimately signed v2 PAIR_REQUEST must verify Proof-of-Possession",
            CryptoUtils.verify(sigInput, signature, viewerKeyPair.public)
        )

        // Modifying iv or tag must invalidate v2 signature (canonical delimited coverage)
        val tamperedTagSigInput = ProtocolV2.buildPairReqSigInput(viewerDeviceId, cameraDeviceId, timestamp, nonce, iv, ct, tag + "A")
        assertFalse(CryptoUtils.verify(tamperedTagSigInput, signature, viewerKeyPair.public))
    }

    @Test
    fun testV2ProofOfPossessionSpoofedPublicKeyAndPkHashRejected() {
        val attackerKeyPair = generateEcKeyPair()
        val victimKeyPair = generateEcKeyPair()
        val attackerPubB64 = CryptoUtils.publicKeyToBase64(attackerKeyPair.public)
        val victimPubB64 = CryptoUtils.publicKeyToBase64(victimKeyPair.public)

        // 1. pkHash pinning defeats MitM substituting attacker's own key even when knowing OTP
        val expectedVictimHash = ProtocolV2.computePublicKeyHash(victimPubB64)
        val attackerHash = ProtocolV2.computePublicKeyHash(attackerPubB64)
        assertFalse(
            "Attacker public key hash must not match pinned QR pkHash",
            ProtocolV2.constantTimeEquals(expectedVictimHash, attackerHash)
        )

        // 2. Claiming victim's key while signing with attacker's key fails PoP
        val sigInput = ProtocolV2.buildPairConfirmSigInput(
            "camera-5678", "viewer-1234", 1_764_000_000_000L, CryptoUtils.generateNonce(), "iv", "ct", "tag"
        )
        val attackerSignature = CryptoUtils.sign(sigInput, attackerKeyPair.private)
        assertFalse(
            "Envelope signed by attacker key must fail PoP against victim public key",
            CryptoUtils.verify(sigInput, attackerSignature, victimKeyPair.public)
        )
    }

    @Test
    fun testProofOfPossessionCorruptedSignatureRejected() {
        val viewerKeyPair = generateEcKeyPair()
        val sigInput = ProtocolV2.buildE2eeSigInput(
            "viewer-1234", "camera-5678", 1_764_000_000_000L, CryptoUtils.generateNonce(), "iv", "ct", "tag"
        )
        assertFalse(
            "Corrupted signature must return false",
            CryptoUtils.verify(sigInput, "corrupted-invalid-base64-signature!", viewerKeyPair.public)
        )
    }

    @Test
    fun testPeerRateLimiterEnforcesBurstAndAuthFailureCooldown() {
        val limiter = PeerRateLimiter(
            maxBurstTokens = 3.0,
            refillTokensPerSec = 1.0,
            failureThreshold = 2,
            failureWindowMs = 10_000L,
            cooldownMs = 5_000L
        )
        assertTrue(limiter.tryAcquire("peer-a", 1_000L))
        assertTrue(limiter.tryAcquire("peer-a", 1_000L))
        assertTrue(limiter.tryAcquire("peer-a", 1_000L))
        assertFalse("4th immediate packet must be throttled", limiter.tryAcquire("peer-a", 1_000L))
        assertTrue("1s later token refills", limiter.tryAcquire("peer-a", 2_000L))

        // Failure cooldown trigger
        assertFalse(limiter.recordAuthFailure("peer-b", 10_000L))
        assertTrue("2nd failure triggers cooldown", limiter.recordAuthFailure("peer-b", 10_500L))
        assertFalse("Packets during 5s cooldown must be dropped", limiter.tryAcquire("peer-b", 12_000L))
        assertTrue("Packets after cooldown expires must be allowed", limiter.tryAcquire("peer-b", 15_600L))
    }
}
