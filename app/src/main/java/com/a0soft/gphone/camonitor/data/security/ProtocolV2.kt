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
    const val MAX_SDP_CHARS = 32_768
    const val MAX_SDP_LINES = 512
    const val MAX_SDP_MEDIA_SECTIONS = 3

    private val ALLOWED_SDP_MEDIA_TYPES = setOf("video", "audio", "application")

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

    // --------------------------------------------------------- WebRTC SDP & ICE Guards

    fun extractIceCandidateIp(candidateSdp: String): String {
        val parts = candidateSdp.trim().split(Regex("\\s+"))
        return if (parts.size >= 5) parts[4] else ""
    }

    private fun parseIpv6Part(part: String, allowIpv4Tail: Boolean): IntArray? {
        if (part.isEmpty()) return IntArray(0)
        val tokens = part.split(':')
        val groups = ArrayList<Int>(8)
        for (i in tokens.indices) {
            val tok = tokens[i]
            if (tok.isEmpty()) return null
            if ('.' in tok) {
                if (!allowIpv4Tail || i != tokens.lastIndex) return null
                val octets = tok.split('.')
                if (octets.size != 4) return null
                val b0 = octets[0].takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                val b1 = octets[1].takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                val b2 = octets[2].takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                val b3 = octets[3].takeIf { it.length in 1..3 && it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
                groups.add((b0 shl 8) or b1)
                groups.add((b2 shl 8) or b3)
            } else {
                if (tok.length !in 1..4 || !tok.all { c -> c in '0'..'9' || c in 'a'..'f' }) return null
                groups.add(tok.toInt(16))
            }
        }
        return groups.toIntArray()
    }

    private fun expandIpv6Groups(ip: String): IntArray? {
        val halves = ip.split("::")
        if (halves.size > 2) return null
        if (halves.size == 1) {
            val all = parseIpv6Part(halves[0], allowIpv4Tail = true) ?: return null
            return if (all.size == 8) all else null
        }
        val head = parseIpv6Part(halves[0], allowIpv4Tail = false) ?: return null
        val tail = parseIpv6Part(halves[1], allowIpv4Tail = true) ?: return null
        val fillCount = 8 - head.size - tail.size
        if (fillCount < 1) return null
        val out = IntArray(8)
        System.arraycopy(head, 0, out, 0, head.size)
        System.arraycopy(tail, 0, out, head.size + fillCount, tail.size)
        return out
    }

    /**
     * Rejects loopback and unspecified addresses (127.x.x.x, ::1, 0.0.0.0, ::,
     * expanded IPv6 equivalents, and IPv4-mapped IPv6 forms like ::ffff:127.0.0.1)
     * that can never route to a remote peer and can trigger Chrome LNA socket teardown.
     */
    fun isDisallowedLoopbackIceCandidate(candidateSdp: String): Boolean {
        val ip = extractIceCandidateIp(candidateSdp).lowercase()
        if (ip.isEmpty()) return false
        if (':' !in ip) {
            return ip == "0.0.0.0" || ip.startsWith("127.")
        }
        val g = expandIpv6Groups(ip) ?: return false
        val headZero = g[0] == 0 && g[1] == 0 && g[2] == 0 && g[3] == 0 && g[4] == 0
        if (!headZero) return false
        // Unspecified (::, 0:0:0:0:0:0:0:0) or loopback (::1, 0:0:0:0:0:0:0:1)
        if (g[5] == 0 && g[6] == 0 && (g[7] == 0 || g[7] == 1)) return true
        // IPv4-mapped IPv6 (::ffff:0.0.0.0, ::ffff:127.x.x.x, ::ffff:7f00:1, expanded forms)
        if (g[5] == 0xffff) {
            if (g[6] == 0 && g[7] == 0) return true
            if ((g[6] ushr 8) == 127) return true
        }
        return false
    }

    /**
     * Structural defense-in-depth validator for remote WebRTC OFFER/ANSWER SDPs.
     * Enforces bounded size/lines, v=0 header, no control chars, and allowlisted
     * media sections (video/audio/application only, 1..3 sections).
     */
    fun isValidRemoteSdp(sdp: String): Boolean {
        if (sdp.isBlank() || sdp.length > MAX_SDP_CHARS) return false
        for (ch in sdp) {
            if (ch < ' ' && ch != '\r' && ch != '\n' && ch != '\t') return false
        }
        val lines = sdp.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines.size > MAX_SDP_LINES) return false
        if (lines.first() != "v=0") return false

        var mediaCount = 0
        for (line in lines) {
            if (line.startsWith("m=")) {
                mediaCount++
                if (mediaCount > MAX_SDP_MEDIA_SECTIONS) return false
                val mediaType = line.substring(2).substringBefore(' ').trim()
                if (mediaType !in ALLOWED_SDP_MEDIA_TYPES) return false
            }
        }
        return mediaCount in 1..MAX_SDP_MEDIA_SECTIONS
    }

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
