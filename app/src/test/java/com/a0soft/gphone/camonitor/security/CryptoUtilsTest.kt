package com.a0soft.gphone.camonitor.security

import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class CryptoUtilsTest {

    @Test
    fun testEcKeyGenerationAndSignatureVerification() {
        val keyPair = CryptoUtils.generateSoftwareEcKeyPair()
        val data = "Hello, CamMonitor Security!".toByteArray(Charsets.UTF_8)

        val signature = CryptoUtils.sign(data, keyPair.private)
        assertNotNull(signature)
        assertTrue(signature.isNotEmpty())

        val isValid = CryptoUtils.verify(data, signature, keyPair.public)
        assertTrue("Signature should be valid with matching key pair", isValid)
    }

    @Test
    fun testSignatureVerification_TamperedData_Fails() {
        val keyPair = CryptoUtils.generateSoftwareEcKeyPair()
        val originalData = "Authorized payload".toByteArray(Charsets.UTF_8)
        val tamperedData = "Malicious modified payload".toByteArray(Charsets.UTF_8)

        val signature = CryptoUtils.sign(originalData, keyPair.private)
        val isValid = CryptoUtils.verify(tamperedData, signature, keyPair.public)

        assertFalse("Tampered data must fail signature verification", isValid)
    }

    @Test
    fun testAesGcmEncryptionWithAadAndStrictLengths() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val plaintext = "CamMonitor Secret SDP and ICE Candidates".toByteArray(Charsets.UTF_8)
        val aad = ProtocolV2.buildE2eeAad("pa-1", "pb-1", 1_764_000_000_000L, "a".repeat(32))

        val (ciphertext, iv, tag) = CryptoUtils.encryptAesGcm(plaintext, key, aad)
        assertEquals(12, Base64.getDecoder().decode(iv).size)
        assertEquals(16, Base64.getDecoder().decode(tag).size)

        val decrypted = CryptoUtils.decryptAesGcm(ciphertext, iv, tag, key, aad)
        assertEquals("Decrypted plaintext must match original", String(plaintext), String(decrypted))

        // Wrong AAD must fail
        try {
            CryptoUtils.decryptAesGcm(ciphertext, iv, tag, key, "wrong-aad".toByteArray())
            fail("Expected AES-GCM failure on AAD mismatch")
        } catch (_: Exception) {
            // expected
        }

        // Wrong IV length (16B instead of 12B) must fail
        val badIv = Base64.getEncoder().encodeToString(ByteArray(16))
        try {
            CryptoUtils.decryptAesGcm(ciphertext, badIv, tag, key, aad)
            fail("Expected IllegalArgumentException for 16-byte IV")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Wrong tag length (12B instead of 16B) must fail
        val badTag = Base64.getEncoder().encodeToString(ByteArray(12))
        try {
            CryptoUtils.decryptAesGcm(ciphertext, iv, badTag, key, aad)
            fail("Expected IllegalArgumentException for 12-byte tag")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun testDirectionalEcdhKeyAgreementAndMailboxKey() {
        val deviceA = CryptoUtils.generateSoftwareEcKeyPair()
        val deviceB = CryptoUtils.generateSoftwareEcKeyPair()

        val keyABFromA = CryptoUtils.deriveEcdhEncKey(deviceA.private, deviceB.public, "pa-1", "pb-1")
        val keyABFromB = CryptoUtils.deriveEcdhEncKey(deviceB.private, deviceA.public, "pa-1", "pb-1")
        val keyBAFromB = CryptoUtils.deriveEcdhEncKey(deviceB.private, deviceA.public, "pb-1", "pa-1")

        assertEquals(32, keyABFromA.size)
        assertArrayEquals("Directional PA->PB key must match across both peers", keyABFromA, keyABFromB)
        assertFalse("PA->PB and PB->PA directional keys must differ", keyABFromA.contentEquals(keyBAFromB))

        val mbA = CryptoUtils.derivePairMailboxKey(deviceA.private, deviceB.public)
        val mbB = CryptoUtils.derivePairMailboxKey(deviceB.private, deviceA.public)
        assertArrayEquals("Pair mailbox keys must match symmetrically", mbA, mbB)
        assertFalse("Mailbox key must differ from E2EE key", mbA.contentEquals(keyABFromA))

        CryptoUtils.evictPeerKey(CryptoUtils.publicKeyToBase64(deviceB.public))
        val keyABAfterEvict = CryptoUtils.deriveEcdhEncKey(deviceA.private, deviceB.public, "pa-1", "pb-1")
        assertArrayEquals("Re-derived key after cache eviction must match", keyABFromA, keyABAfterEvict)
    }

    @Test
    fun testRfc5869HkdfSha256AndOtpKeySeparation() {
        // RFC 5869 Appendix A.1 vector
        val ikm = ByteArray(22) { 0x0b }
        val salt = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c)
        val info = byteArrayOf(0xf0.toByte(), 0xf1.toByte(), 0xf2.toByte(), 0xf3.toByte(), 0xf4.toByte(), 0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(), 0xf8.toByte(), 0xf9.toByte())
        val okm = CryptoUtils.hkdfSha256(ikm, salt, info, 42)
        val hex = okm.joinToString("") { "%02x".format(it) }
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex
        )

        // Empty salt must equal 32 zero bytes per RFC 5869 §2.2
        val emptySalt = CryptoUtils.hkdfSha256(ikm, ByteArray(0), info, 32)
        val zeroSalt = CryptoUtils.hkdfSha256(ikm, ByteArray(32), info, 32)
        assertArrayEquals(zeroSalt, emptySalt)

        // OTP domain-separated keys
        val otp = CryptoUtils.generateOtp()
        assertTrue(otp.length >= ProtocolV2.OTP_MIN_LENGTH)
        val reqKey = CryptoUtils.deriveOtpReqKey(otp)
        val confirmKey = CryptoUtils.deriveOtpConfirmKey(otp)
        val topicKey = CryptoUtils.derivePairTopicKey(otp)
        assertFalse(reqKey.contentEquals(confirmKey))
        assertFalse(reqKey.contentEquals(topicKey))
        assertFalse(confirmKey.contentEquals(topicKey))
    }

    @Test
    fun testProtocolV2OpaqueTopicsPkHashAndIdentifiers() {
        val kp = CryptoUtils.generateSoftwareEcKeyPair()
        val pubB64 = CryptoUtils.publicKeyToBase64(kp.public)
        val pkHash = ProtocolV2.computePublicKeyHash(pubB64)
        assertTrue(ProtocolV2.PK_HASH_REGEX.matches(pkHash))
        assertTrue(ProtocolV2.constantTimeEquals(pkHash, pkHash))
        assertFalse(ProtocolV2.constantTimeEquals(pkHash, "X".repeat(22)))

        assertTrue(Regex("^c-[0-9a-f]{16}$").matches(CryptoUtils.generateOpaqueClientId()))
        assertTrue(ProtocolV2.SESSION_ID_REGEX.matches(CryptoUtils.generateSessionId()))
        assertTrue(ProtocolV2.NONCE_HEX_REGEX.matches(CryptoUtils.generateNonce()))

        val topicKey = CryptoUtils.derivePairTopicKey(CryptoUtils.generateOtp())
        val paTopic = ProtocolV2.derivePairPaRxTopic(topicKey, "pa-1")
        val pbTopic = ProtocolV2.derivePairPbRxTopic(topicKey, "pa-1", "pb-1")
        assertTrue(Regex("^[0-9a-f]{2}/[0-9a-f]{30}$").matches(paTopic))
        assertTrue(Regex("^[0-9a-f]{2}/[0-9a-f]{30}$").matches(pbTopic))
        assertNotEquals(paTopic, pbTopic)

        val mailboxKey = ByteArray(32) { 7 }
        val nowMs = 1_764_000_000_000L
        val window = ProtocolV2.derivePairedRxTopicsWindow(mailboxKey, "pb-1", nowMs)
        assertEquals(3, window.size)
        assertEquals(3, window.toSet().size)
        assertEquals(ProtocolV2.derivePairedRxTopic(mailboxKey, "pb-1", ProtocolV2.dayBucketFor(nowMs)), window[1])
    }

    @Test
    fun testSoftwareKeyPairSerialization() {
        val original = CryptoUtils.generateSoftwareEcKeyPair()
        val (priv, pub) = CryptoUtils.softwareKeyPairToBase64(original)

        val restored = CryptoUtils.softwareKeyPairFromBase64(priv, pub)
        assertArrayEquals("Private key bytes must match", original.private.encoded, restored.private.encoded)
        assertArrayEquals("Public key bytes must match", original.public.encoded, restored.public.encoded)

        val data = "Verification test".toByteArray(Charsets.UTF_8)
        val sig = CryptoUtils.sign(data, restored.private)
        assertTrue(CryptoUtils.verify(data, sig, restored.public))
    }

    @Test
    fun testEcdhKeyCachingAndDefensiveClone() {
        val deviceA = CryptoUtils.generateSoftwareEcKeyPair()
        val deviceB = CryptoUtils.generateSoftwareEcKeyPair()

        val first = CryptoUtils.deriveEcdhEncKey(deviceA.private, deviceB.public, "a", "b")
        val originalCopy = first.clone()

        first[0] = (first[0].toInt() xor 0xFF).toByte()

        val second = CryptoUtils.deriveEcdhEncKey(deviceA.private, deviceB.public, "a", "b")
        assertArrayEquals("Cached ECDH key must be unaffected by caller mutation", originalCopy, second)
    }

    @Test
    fun testConcurrentEcdhAndSigningThreadSafety() {
        val deviceA = CryptoUtils.generateSoftwareEcKeyPair()
        val deviceB = CryptoUtils.generateSoftwareEcKeyPair()
        val expectedShared = CryptoUtils.deriveEcdhEncKey(deviceA.private, deviceB.public, "pa", "pb")
        val payload = "Concurrent ICE candidate envelope".toByteArray(Charsets.UTF_8)

        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (1..16).map { index ->
            Thread {
                try {
                    repeat(25) {
                        if (index % 2 == 0) {
                            val derived = CryptoUtils.deriveEcdhEncKey(deviceA.private, deviceB.public, "pa", "pb")
                            assertArrayEquals(expectedShared, derived)
                        } else {
                            val sig = CryptoUtils.sign(payload, deviceA.private)
                            assertTrue(CryptoUtils.verify(payload, sig, deviceA.public))
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000L) }
        assertTrue("Expected zero concurrency errors, but got: $errors", errors.isEmpty())
    }
}
