package com.a0soft.gphone.camonitor.data.security

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Protocol v2 wire invariants, RFC 5869 HKDF domain-separation constants,
 * canonical AAD / signature input builders, and opaque MQTT topic derivation.
 */
object ProtocolV2 {
    const val PROTOCOL_VERSION = 2

    const val GCM_IV_BYTES = 12
    const val GCM_TAG_BYTES = 16
    const val GCM_TAG_BITS = 128

    const val OTP_MIN_LENGTH = 32
    const val PK_HASH_BYTES = 16

    const val DAY_BUCKET_MS = 86_400_000L
    const val TIMESTAMP_TOLERANCE_MS = 120_000L
    const val NONCE_RETENTION_MS = 120_000L

    const val MAX_MQTT_PAYLOAD_BYTES = 65_536
    const val MAX_PAIR_PAYLOAD_BYTES = 16_384
    const val MAX_DATACHANNEL_BYTES = 4_096
    const val MAX_SEEN_NONCES = 2_000
    const val MAX_ICE_CANDIDATES_PER_PEER = 200

    val NONCE_HEX_REGEX = Regex("^[0-9a-f]{32}$")
    val PK_HASH_REGEX = Regex("^[A-Za-z0-9_-]{22}$")
    val SESSION_ID_REGEX = Regex("^[0-9a-f]{16,64}$")
    val DEVICE_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")

    // HKDF-SHA256 Domain Separation Constants
    val OTP_SALT: ByteArray = "CamMonitor-v2-OTP-Salt".toByteArray(Charsets.UTF_8)
    val OTP_REQ_INFO: ByteArray = "CamMonitor-v2-OTP-Req".toByteArray(Charsets.UTF_8)
    val OTP_CONFIRM_INFO: ByteArray = "CamMonitor-v2-OTP-Confirm".toByteArray(Charsets.UTF_8)
    val OTP_TOPIC_INFO: ByteArray = "CamMonitor-v2-Pair-Topic".toByteArray(Charsets.UTF_8)

    val ECDH_SALT: ByteArray = "CamMonitor-v2-ECDH-Salt".toByteArray(Charsets.UTF_8)
    val ECDH_TOPIC_INFO: ByteArray = "CamMonitor-v2-Topic-Key".toByteArray(Charsets.UTF_8)
    const val ECDH_E2EE_INFO_PREFIX = "CamMonitor-v2-E2EE|"

    // --------------------------------------------------------- Public Key Hash

    fun computePublicKeyHash(publicKeyBase64: String): String {
        val spkiBytes = Base64.getDecoder().decode(publicKeyBase64.trim())
        val digest = MessageDigest.getInstance("SHA-256").digest(spkiBytes)
        val truncated = digest.copyOfRange(0, PK_HASH_BYTES)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(truncated)
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
    }

    // --------------------------------------------------------- Opaque Topics

    fun dayBucketFor(epochMs: Long): Long = Math.floorDiv(epochMs, DAY_BUCKET_MS)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun formatOpaqueTopic(macBytes: ByteArray): String {
        require(macBytes.size >= 16) { "MAC output must be at least 16 bytes" }
        val sb = StringBuilder(33)
        for (i in 0 until 16) {
            if (i == 1) sb.append('/')
            val v = macBytes[i].toInt() and 0xff
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0f])
        }
        return sb.toString()
    }

    fun derivePairPaRxTopic(pairTopicKey: ByteArray, paDeviceId: String): String {
        val mac = hmacSha256(pairTopicKey, "pa-rx|$paDeviceId".toByteArray(Charsets.UTF_8))
        return formatOpaqueTopic(mac)
    }

    fun derivePairPbRxTopic(pairTopicKey: ByteArray, paDeviceId: String, pbDeviceId: String): String {
        val mac = hmacSha256(pairTopicKey, "pb-rx|$paDeviceId|$pbDeviceId".toByteArray(Charsets.UTF_8))
        return formatOpaqueTopic(mac)
    }

    fun derivePairedRxTopic(mailboxKey: ByteArray, recipientId: String, dayBucket: Long): String {
        val mac = hmacSha256(mailboxKey, "rx|$recipientId|$dayBucket".toByteArray(Charsets.UTF_8))
        return formatOpaqueTopic(mac)
    }

    fun derivePairedRxTopicsWindow(mailboxKey: ByteArray, recipientId: String, nowMs: Long): List<String> {
        val current = dayBucketFor(nowMs)
        return listOf(current - 1L, current, current + 1L).map { bucket ->
            derivePairedRxTopic(mailboxKey, recipientId, bucket)
        }
    }

    // --------------------------------------------------------- Canonical AAD & Signatures

    fun buildE2eeAad(senderId: String, recipientId: String, timestamp: Long, nonce: String): ByteArray =
        "cm2|e2ee|$senderId|$recipientId|$timestamp|$nonce".toByteArray(Charsets.UTF_8)

    fun buildE2eeSigInput(
        senderId: String,
        recipientId: String,
        timestamp: Long,
        nonce: String,
        iv: String,
        ciphertext: String,
        tag: String
    ): ByteArray =
        "cm2|e2ee|$senderId|$recipientId|$timestamp|$nonce|$iv|$ciphertext|$tag".toByteArray(Charsets.UTF_8)

    fun buildPairReqAad(paDeviceId: String, timestamp: Long, nonce: String): ByteArray =
        "cm2|pair-req|$paDeviceId|$timestamp|$nonce".toByteArray(Charsets.UTF_8)

    fun buildPairReqSigInput(
        pbDeviceId: String,
        paDeviceId: String,
        timestamp: Long,
        nonce: String,
        iv: String,
        ciphertext: String,
        tag: String
    ): ByteArray =
        "cm2|pair-req|$pbDeviceId|$paDeviceId|$timestamp|$nonce|$iv|$ciphertext|$tag".toByteArray(Charsets.UTF_8)

    fun buildPairConfirmAad(paDeviceId: String, pbDeviceId: String, timestamp: Long, nonce: String): ByteArray =
        "cm2|pair-confirm|$paDeviceId|$pbDeviceId|$timestamp|$nonce".toByteArray(Charsets.UTF_8)

    fun buildPairConfirmSigInput(
        paDeviceId: String,
        pbDeviceId: String,
        timestamp: Long,
        nonce: String,
        iv: String,
        ciphertext: String,
        tag: String
    ): ByteArray =
        "cm2|pair-confirm|$paDeviceId|$pbDeviceId|$timestamp|$nonce|$iv|$ciphertext|$tag".toByteArray(Charsets.UTF_8)

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0f]
        }
        return String(out)
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )
}
