package com.a0soft.gphone.camonitor.security

import com.a0soft.gphone.camonitor.data.model.SignalingEnvelope
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

class WebViewerCryptoInteropTest {

    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "docs/viewer/test/interop-bridge.mjs").exists()) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate repository root containing docs/viewer/test/interop-bridge.mjs")
    }

    private fun isNodeAvailable(): Boolean {
        return try {
            val proc = ProcessBuilder("node", "--version").start()
            proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0
        } catch (_: Exception) {
            false
        }
    }

    @Test
    fun testBidirectionalProtocolV2CryptoAndSignalingInteropWithWebViewer() {
        assumeTrue("Node.js runtime required for cross-platform WebCrypto interop test", isNodeAvailable())
        val repoRoot = findRepoRoot()
        val bridgeScript = File(repoRoot, "docs/viewer/test/interop-bridge.mjs")

        val paId = "11111111-1111-4111-8111-111111111111"
        val pbId = "22222222-2222-4222-8222-222222222222"
        val paKeys = CryptoUtils.generateSoftwareEcKeyPair()
        val paPubB64 = CryptoUtils.publicKeyToBase64(paKeys.public)
        val paPkHash = ProtocolV2.computePublicKeyHash(paPubB64)
        val otp = CryptoUtils.generateOtp()
        val otpReqKey = CryptoUtils.deriveOtpReqKey(otp)
        val otpConfirmKey = CryptoUtils.deriveOtpConfirmKey(otp)
        val pairTopicKey = CryptoUtils.derivePairTopicKey(otp)
        val pairPaRxTopic = ProtocolV2.derivePairPaRxTopic(pairTopicKey, paId)
        val pairPbRxTopic = ProtocolV2.derivePairPbRxTopic(pairTopicKey, paId, pbId)

        val now = 1_764_000_000_000L
        val confirmMsg = SignalingMessage.PairConfirm(
            paDeviceId = paId,
            paName = "Nursery Cam 寶寶",
            paPublicKeyBase64 = paPubB64
        )
        val confirmNonce = CryptoUtils.generateNonce()
        val confirmAad = ProtocolV2.buildPairConfirmAad(paId, pbId, now, confirmNonce)
        val (confirmCipher, confirmIv, confirmTag) = CryptoUtils.encryptAesGcm(
            confirmMsg.toJson().toByteArray(Charsets.UTF_8),
            otpConfirmKey,
            confirmAad
        )
        val confirmSigInput = ProtocolV2.buildPairConfirmSigInput(
            paId, pbId, now, confirmNonce, confirmIv, confirmCipher, confirmTag
        )
        val confirmSig = CryptoUtils.sign(confirmSigInput, paKeys.private)
        val confirmEnvelope = SignalingEnvelope(
            version = ProtocolV2.PROTOCOL_VERSION,
            timestamp = now,
            nonce = confirmNonce,
            iv = confirmIv,
            ciphertext = confirmCipher,
            tag = confirmTag,
            signature = confirmSig
        )

        // Raw AES-GCM + AAD & ECDSA primitive checks
        val rawPlain = "Hello WebCrypto v2 from Android CryptoUtils! 你好"
        val rawAad = "cm2|raw-test|$paId|$now"
        val rawAesKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val (rawCipher, rawIv, rawTag) = CryptoUtils.encryptAesGcm(
            rawPlain.toByteArray(Charsets.UTF_8),
            rawAesKey,
            rawAad.toByteArray(Charsets.UTF_8)
        )
        val rawSig = CryptoUtils.sign(rawPlain.toByteArray(Charsets.UTF_8), paKeys.private)

        val inputJson = JSONObject().apply {
            put("now", now)
            put("paId", paId)
            put("pbId", pbId)
            put("paPubB64", paPubB64)
            put("paPkHash", paPkHash)
            put("otp", otp)
            put("otpReqKeyB64", Base64.getEncoder().encodeToString(otpReqKey))
            put("otpConfirmKeyB64", Base64.getEncoder().encodeToString(otpConfirmKey))
            put("pairTopicKeyB64", Base64.getEncoder().encodeToString(pairTopicKey))
            put("pairPaRxTopic", pairPaRxTopic)
            put("pairPbRxTopic", pairPbRxTopic)
            put("rawPlain", rawPlain)
            put("rawAad", rawAad)
            put("rawAesKeyB64", Base64.getEncoder().encodeToString(rawAesKey))
            put("rawCipher", rawCipher)
            put("rawIv", rawIv)
            put("rawTag", rawTag)
            put("rawSig", rawSig)
            put("confirmEnvelope", JSONObject(confirmEnvelope.toJson()))
        }.toString()

        val proc = ProcessBuilder("node", bridgeScript.absolutePath)
            .directory(repoRoot)
            .redirectErrorStream(false)
            .start()
        proc.outputStream.use { it.write(inputJson.toByteArray(Charsets.UTF_8)) }
        val stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("Node interop bridge timed out", proc.waitFor(15, TimeUnit.SECONDS))
        assertEquals("Node interop bridge failed: $stderr\nstdout=$stdout", 0, proc.exitValue())

        val out = JSONObject(stdout)
        assertTrue("Node bridge must verify PA v2 primitives", out.getBoolean("verifiedAndroidVectors"))

        // Verify Web -> Android direction using Android CryptoUtils + ProtocolV2
        val pbPubB64 = out.getString("pbPubB64")
        val pbPubKey = CryptoUtils.publicKeyFromBase64(pbPubB64)

        // 1. Directional ECDH keys & pair mailbox key & daily opaque topics match bit-for-bit
        val androidPbToPaKey = CryptoUtils.deriveEcdhEncKey(paKeys.private, pbPubKey, pbId, paId)
        val androidPaToPbKey = CryptoUtils.deriveEcdhEncKey(paKeys.private, pbPubKey, paId, pbId)
        val androidMailboxKey = CryptoUtils.derivePairMailboxKey(paKeys.private, pbPubKey)
        assertEquals(out.getString("webPbToPaKeyB64"), Base64.getEncoder().encodeToString(androidPbToPaKey))
        assertEquals(out.getString("webPaToPbKeyB64"), Base64.getEncoder().encodeToString(androidPaToPbKey))
        assertEquals(out.getString("webMailboxKeyB64"), Base64.getEncoder().encodeToString(androidMailboxKey))

        val dayBucket = ProtocolV2.dayBucketFor(now)
        assertEquals(out.getString("webPaDailyRxTopic"), ProtocolV2.derivePairedRxTopic(androidMailboxKey, paId, dayBucket))
        assertEquals(out.getString("webPbDailyRxTopic"), ProtocolV2.derivePairedRxTopic(androidMailboxKey, pbId, dayBucket))

        // 2. Verify & decrypt Web -> Android v2 PAIR_REQUEST (GCM-first with AAD + canonical PoP sig)
        val pairReqEnv = SignalingEnvelope.fromJson(out.getJSONObject("pairRequestEnvelope").toString())!!
        val pairReqAad = ProtocolV2.buildPairReqAad(paId, pairReqEnv.timestamp, pairReqEnv.nonce)
        val pairReqPlain = String(
            CryptoUtils.decryptAesGcm(pairReqEnv.ciphertext, pairReqEnv.iv, pairReqEnv.tag, otpReqKey, pairReqAad),
            Charsets.UTF_8
        )
        val pairReqMsg = SignalingMessage.fromJson(pairReqPlain) as? SignalingMessage.PairRequest
        assertNotNull(pairReqMsg)
        assertEquals(pbId, pairReqMsg?.pbDeviceId)
        assertEquals(pbPubB64, pairReqMsg?.pbPublicKeyBase64)
        val pairReqSigInput = ProtocolV2.buildPairReqSigInput(
            pbId, paId, pairReqEnv.timestamp, pairReqEnv.nonce, pairReqEnv.iv, pairReqEnv.ciphertext, pairReqEnv.tag
        )
        assertTrue("Web v2 PAIR_REQUEST PoP signature must verify in Android", CryptoUtils.verify(pairReqSigInput, pairReqEnv.signature, pbPubKey))

        // 3. Verify & decrypt Web -> Android v2 OFFER (directional PB->PA key + AAD + canonical sig + sid)
        val offerEnv = SignalingEnvelope.fromJson(out.getJSONObject("offerEnvelope").toString())!!
        val offerAad = ProtocolV2.buildE2eeAad(pbId, paId, offerEnv.timestamp, offerEnv.nonce)
        val offerPlain = String(
            CryptoUtils.decryptAesGcm(offerEnv.ciphertext, offerEnv.iv, offerEnv.tag, androidPbToPaKey, offerAad),
            Charsets.UTF_8
        )
        val offerSigInput = ProtocolV2.buildE2eeSigInput(
            pbId, paId, offerEnv.timestamp, offerEnv.nonce, offerEnv.iv, offerEnv.ciphertext, offerEnv.tag
        )
        assertTrue("Web v2 OFFER ECDSA signature must verify in Android", CryptoUtils.verify(offerSigInput, offerEnv.signature, pbPubKey))
        val offerMsg = SignalingMessage.fromJson(offerPlain) as? SignalingMessage.Offer
        assertNotNull(offerMsg)
        assertEquals("v=0\r\no=- 42 2 IN IP4 127.0.0.1", offerMsg?.sdp)
        val expectedSid = out.getString("offerSid")
        assertEquals(expectedSid, offerMsg?.sid)

        // 4. Send Android -> Web v2 ANSWER (directional PA->PB key + AAD + canonical sig + matching sid)
        val answerTs = now + 1000L
        val answerMsg = SignalingMessage.Answer(
            sdp = "v=0\r\nanswer-sdp",
            sid = expectedSid,
            cameraName = "Nursery Cam 寶寶",
            fps = 20
        )
        val answerNonce = CryptoUtils.generateNonce()
        val answerAad = ProtocolV2.buildE2eeAad(paId, pbId, answerTs, answerNonce)
        val (ansCipher, ansIv, ansTag) = CryptoUtils.encryptAesGcm(
            answerMsg.toJson().toByteArray(Charsets.UTF_8),
            androidPaToPbKey,
            answerAad
        )
        val ansSig = CryptoUtils.sign(
            ProtocolV2.buildE2eeSigInput(paId, pbId, answerTs, answerNonce, ansIv, ansCipher, ansTag),
            paKeys.private
        )
        val ansEnv = SignalingEnvelope(
            version = ProtocolV2.PROTOCOL_VERSION,
            timestamp = answerTs,
            nonce = answerNonce,
            iv = ansIv,
            ciphertext = ansCipher,
            tag = ansTag,
            signature = ansSig
        )

        val checkProc = ProcessBuilder("node", bridgeScript.absolutePath, "--verify-answer")
            .directory(repoRoot)
            .start()
        val checkPayload = JSONObject().apply {
            put("now", answerTs)
            put("pbId", pbId)
            put("paId", paId)
            put("paPubB64", paPubB64)
            put("pbPkcs8B64", out.getString("pbPkcs8B64"))
            put("expectedSid", expectedSid)
            put("answerEnvelope", JSONObject(ansEnv.toJson()))
        }.toString()
        checkProc.outputStream.use { it.write(checkPayload.toByteArray(Charsets.UTF_8)) }
        val checkOut = checkProc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val checkErr = checkProc.errorStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue("Second bridge run timed out", checkProc.waitFor(15, TimeUnit.SECONDS))
        assertEquals("Answer verification in WebCrypto failed: $checkErr", 0, checkProc.exitValue())
        val checkJson = JSONObject(checkOut)
        assertEquals("v=0\r\nanswer-sdp", checkJson.getString("sdp"))
        assertEquals("Nursery Cam 寶寶", checkJson.getString("cameraName"))
        assertEquals(20, checkJson.getInt("fps"))
        assertEquals(expectedSid, checkJson.getString("sid"))
    }
}
