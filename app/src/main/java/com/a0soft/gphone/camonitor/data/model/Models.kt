package com.a0soft.gphone.camonitor.data.model

import com.a0soft.gphone.camonitor.config.AppConfig
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import org.json.JSONObject

/**
 * Structured outcome of parsing a QR code or `#pair=` link.
 * Distinguishes protocol version mismatch from malformed QR payloads so UI can guide upgrades.
 */
sealed class PairingParseResult {
    data class Success(val payload: PairingPayload) : PairingParseResult()
    data class VersionMismatch(val foundVersion: Int) : PairingParseResult()
    object Invalid : PairingParseResult()
}

/**
 * Protocol v2 QR Code Pairing schema exchanged between Camera PA and Viewer PB.
 */
data class PairingPayload(
    val ver: Int = ProtocolV2.PROTOCOL_VERSION,
    val deviceId: String,
    val name: String,
    val secret: String, // 256-bit Base64 OTP secret (>= 32 chars)
    val pkHash: String, // 128-bit Base64url SHA-256 fingerprint of PA SPKI public key (22 chars)
    val broker: String? = null
) {
    fun toJson(): String {
        return JSONObject().apply {
            put("ver", ver)
            put("deviceId", deviceId)
            put("name", name)
            put("secret", secret)
            put("pkHash", pkHash)
            broker?.let { put("broker", it) }
        }.toString()
    }

    fun toPairingUrl(baseUrl: String = DEFAULT_WEB_VIEWER_BASE_URL): String {
        val cleanBase = baseUrl.substringBefore('#')
        val encoded = java.util.Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(toJson().toByteArray(Charsets.UTF_8))
        return "$cleanBase$PAIR_FRAGMENT_PREFIX$encoded"
    }

    companion object {
        const val DEFAULT_WEB_VIEWER_BASE_URL = AppConfig.WEB_VIEWER_BASE_URL
        const val PAIR_FRAGMENT_PREFIX = "#pair="

        fun parseJson(jsonStr: String): PairingParseResult {
            return try {
                val json = JSONObject(jsonStr)
                val ver = json.optInt("ver", 1)
                val deviceId = json.optString("deviceId", "").trim()
                val name = json.optString("name", "").trim()
                val secret = json.optString("secret", "").trim()
                if (deviceId.isEmpty() || name.isEmpty() || secret.isEmpty()) {
                    return PairingParseResult.Invalid
                }
                if (ver != ProtocolV2.PROTOCOL_VERSION) {
                    return PairingParseResult.VersionMismatch(ver)
                }
                val pkHash = json.optString("pkHash", "").trim()
                if (!ProtocolV2.DEVICE_ID_REGEX.matches(deviceId) ||
                    secret.length < ProtocolV2.OTP_MIN_LENGTH ||
                    !ProtocolV2.PK_HASH_REGEX.matches(pkHash)
                ) {
                    return PairingParseResult.Invalid
                }
                PairingParseResult.Success(
                    PairingPayload(
                        ver = ver,
                        deviceId = deviceId,
                        name = name,
                        secret = secret,
                        pkHash = pkHash,
                        broker = json.optString("broker", "").trim().takeIf { it.isNotEmpty() }
                    )
                )
            } catch (_: Exception) {
                PairingParseResult.Invalid
            }
        }

        fun fromJson(jsonStr: String): PairingPayload? =
            (parseJson(jsonStr) as? PairingParseResult.Success)?.payload

        /**
         * Parses either a universal `#pair=<base64url>` web viewer URL (or bare `#pair=` / `pair=`
         * token) or raw JSON [PairingPayload]. Distinguishes version mismatch from malformed input.
         */
        fun parseQrContent(raw: String): PairingParseResult {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return PairingParseResult.Invalid
            if (trimmed.startsWith("{")) {
                return parseJson(trimmed)
            }
            return try {
                val tokenStart = when {
                    trimmed.contains(PAIR_FRAGMENT_PREFIX) ->
                        trimmed.substringAfter(PAIR_FRAGMENT_PREFIX)
                    trimmed.startsWith("pair=") ->
                        trimmed.removePrefix("pair=")
                    else -> return PairingParseResult.Invalid
                }
                val token = tokenStart
                    .takeWhile { !it.isWhitespace() && it != '&' && it != '#' }
                    .replace("%3D", "=")
                    .replace("%3d", "=")
                if (token.isEmpty()) return PairingParseResult.Invalid
                val decodedBytes = java.util.Base64.getUrlDecoder().decode(token)
                parseJson(String(decodedBytes, Charsets.UTF_8))
            } catch (_: Exception) {
                PairingParseResult.Invalid
            }
        }

        fun fromQrContent(raw: String): PairingPayload? =
            (parseQrContent(raw) as? PairingParseResult.Success)?.payload
    }
}

/**
 * Persisted record of an authorized viewer or camera.
 * Role is strictly "CAMERA" or "VIEWER" in Protocol v2.
 */
data class PairedDevice(
    val deviceId: String,
    val name: String,
    val publicKeyBase64: String,
    val pairedTimestamp: Long,
    val role: String? = null,
    val broker: String? = null
) {
    fun normalizedRole(): String? = when (role?.uppercase()) {
        ROLE_CAMERA -> ROLE_CAMERA
        ROLE_VIEWER -> ROLE_VIEWER
        else -> null
    }

    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("deviceId", deviceId)
            put("name", name)
            put("publicKeyBase64", publicKeyBase64)
            put("pairedTimestamp", pairedTimestamp)
            normalizedRole()?.let { put("role", it) }
            broker?.takeIf { it.isNotBlank() }?.let { put("broker", it) }
        }
    }

    companion object {
        const val ROLE_CAMERA = "CAMERA"
        const val ROLE_VIEWER = "VIEWER"

        fun fromJson(json: JSONObject): PairedDevice {
            return PairedDevice(
                deviceId = json.getString("deviceId"),
                name = json.getString("name"),
                publicKeyBase64 = json.getString("publicKeyBase64"),
                pairedTimestamp = json.getLong("pairedTimestamp"),
                role = json.optString("role", "").takeIf { it.isNotEmpty() },
                broker = json.optString("broker", "").takeIf { it.isNotEmpty() }
            )
        }
    }
}

/**
 * Protocol v2 zero-metadata encrypted & authenticated signaling envelope sent over public MQTT.
 * Plaintext senderId / recipientId are intentionally omitted on the wire; identity & direction
 * are resolved via opaque per-pair MQTT topics and cryptographically bound in AES-GCM AAD + ECDSA.
 */
data class SignalingEnvelope(
    val version: Int = ProtocolV2.PROTOCOL_VERSION,
    val timestamp: Long,
    val nonce: String,
    val iv: String,
    val ciphertext: String,
    val tag: String,
    val signature: String
) {
    fun toJson(): String {
        return JSONObject().apply {
            put("v", version)
            put("ts", timestamp)
            put("n", nonce)
            put("iv", iv)
            put("ct", ciphertext)
            put("tag", tag)
            put("sig", signature)
        }.toString()
    }

    companion object {
        fun fromJson(jsonStr: String): SignalingEnvelope? {
            return try {
                val json = JSONObject(jsonStr)
                if (!json.has("v") || json.optInt("v", -1) != ProtocolV2.PROTOCOL_VERSION) {
                    return null
                }
                val ts = json.getLong("ts")
                val nonce = json.getString("n")
                val iv = json.getString("iv")
                val ct = json.getString("ct")
                val tag = json.getString("tag")
                val sig = json.getString("sig")
                if (ts <= 0L ||
                    !ProtocolV2.NONCE_HEX_REGEX.matches(nonce) ||
                    iv.isEmpty() ||
                    ct.isEmpty() ||
                    tag.isEmpty() ||
                    sig.isEmpty()
                ) {
                    return null
                }
                SignalingEnvelope(
                    version = ProtocolV2.PROTOCOL_VERSION,
                    timestamp = ts,
                    nonce = nonce,
                    iv = iv,
                    ciphertext = ct,
                    tag = tag,
                    signature = sig
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Inner decrypted payload exchanged via signaling.
 * WebRTC session messages carry a random [sid] bound to the viewer's connection attempt to prevent
 * cross-reload replay of ANSWER / CAMERA_WAKING / ICE_CANDIDATE / REJECT envelopes.
 */
sealed class SignalingMessage {
    data class PairRequest(
        val pbDeviceId: String,
        val pbName: String,
        val pbPublicKeyBase64: String
    ) : SignalingMessage()

    data class PairConfirm(
        val paDeviceId: String,
        val paName: String,
        val paPublicKeyBase64: String
    ) : SignalingMessage()

    data class Offer(
        val sdp: String,
        val sid: String
    ) : SignalingMessage()

    data class Answer(
        val sdp: String,
        val cameraName: String? = null,
        val fps: Int? = null,
        val sid: String
    ) : SignalingMessage()

    data class IceCandidate(
        val sdpMid: String,
        val sdpMLineIndex: Int,
        val sdp: String,
        val sid: String
    ) : SignalingMessage()

    data class Reject(
        val reason: String,
        val sid: String
    ) : SignalingMessage()

    data class CameraWaking(
        val cameraName: String? = null,
        val sid: String
    ) : SignalingMessage()

    fun toJson(): String {
        val json = JSONObject()
        when (this) {
            is PairRequest -> {
                json.put("type", "PAIR_REQUEST")
                json.put("pbDeviceId", pbDeviceId)
                json.put("pbName", pbName)
                json.put("pbPublicKeyBase64", pbPublicKeyBase64)
            }
            is PairConfirm -> {
                json.put("type", "PAIR_CONFIRM")
                json.put("paDeviceId", paDeviceId)
                json.put("paName", paName)
                json.put("paPublicKeyBase64", paPublicKeyBase64)
            }
            is Offer -> {
                json.put("type", "OFFER")
                json.put("sdp", sdp)
                json.put("sid", sid)
            }
            is Answer -> {
                json.put("type", "ANSWER")
                json.put("sdp", sdp)
                cameraName?.let { json.put("cameraName", it) }
                fps?.let { json.put("fps", it) }
                json.put("sid", sid)
            }
            is IceCandidate -> {
                json.put("type", "ICE_CANDIDATE")
                json.put("sdpMid", sdpMid)
                json.put("sdpMLineIndex", sdpMLineIndex)
                json.put("sdp", sdp)
                json.put("sid", sid)
            }
            is Reject -> {
                json.put("type", "REJECT")
                json.put("reason", reason)
                json.put("sid", sid)
            }
            is CameraWaking -> {
                json.put("type", "CAMERA_WAKING")
                cameraName?.let { json.put("cameraName", it) }
                json.put("sid", sid)
            }
        }
        return json.toString()
    }

    companion object {
        private fun requireValidSid(json: JSONObject): String? {
            val sid = json.optString("sid", "").trim()
            return sid.takeIf { ProtocolV2.SESSION_ID_REGEX.matches(it) }
        }

        fun fromJson(jsonStr: String): SignalingMessage? {
            return try {
                val json = JSONObject(jsonStr)
                when (json.getString("type")) {
                    "PAIR_REQUEST" -> {
                        val pbId = json.getString("pbDeviceId").trim()
                        if (!ProtocolV2.DEVICE_ID_REGEX.matches(pbId)) return null
                        PairRequest(
                            pbDeviceId = pbId,
                            pbName = json.getString("pbName"),
                            pbPublicKeyBase64 = json.getString("pbPublicKeyBase64")
                        )
                    }
                    "PAIR_CONFIRM" -> {
                        val paId = json.getString("paDeviceId").trim()
                        if (!ProtocolV2.DEVICE_ID_REGEX.matches(paId)) return null
                        PairConfirm(
                            paDeviceId = paId,
                            paName = json.getString("paName"),
                            paPublicKeyBase64 = json.getString("paPublicKeyBase64")
                        )
                    }
                    "OFFER" -> {
                        val sid = requireValidSid(json) ?: return null
                        Offer(sdp = json.getString("sdp"), sid = sid)
                    }
                    "ANSWER" -> {
                        val sid = requireValidSid(json) ?: return null
                        val rawFps = if (json.has("fps") && !json.isNull("fps")) {
                            json.getInt("fps").takeIf { it in 0..240 }
                        } else null
                        Answer(
                            sdp = json.getString("sdp"),
                            cameraName = json.optString("cameraName", "").takeIf { it.isNotEmpty() },
                            fps = rawFps,
                            sid = sid
                        )
                    }
                    "ICE_CANDIDATE" -> {
                        val sid = requireValidSid(json) ?: return null
                        IceCandidate(
                            sdpMid = json.getString("sdpMid"),
                            sdpMLineIndex = json.getInt("sdpMLineIndex"),
                            sdp = json.getString("sdp"),
                            sid = sid
                        )
                    }
                    "REJECT" -> {
                        val sid = requireValidSid(json) ?: return null
                        Reject(reason = json.getString("reason").take(128), sid = sid)
                    }
                    "CAMERA_WAKING" -> {
                        val sid = requireValidSid(json) ?: return null
                        CameraWaking(
                            cameraName = json.optString("cameraName", "").takeIf { it.isNotEmpty() },
                            sid = sid
                        )
                    }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Real-time connection stages for Viewer Mode connection progress telemetry.
 */
enum class ViewerConnectionStep {
    CONNECTING_NETWORK,
    REACHING_CAMERA,
    ESTABLISHING_LINK,
    STARTING_VIDEO
}

/**
 * Immutable snapshot of the Viewer's 4-step connection pipeline and bounded countdown state.
 */
data class ViewerConnectionProgress(
    val currentStep: ViewerConnectionStep = ViewerConnectionStep.CONNECTING_NETWORK,
    val step1DurationMs: Long? = null,
    val step2DurationMs: Long? = null,
    val step3DurationMs: Long? = null,
    val step4DurationMs: Long? = null,
    val attempt: Int = 1,
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    val remainingTimeoutSec: Int = DEFAULT_TIMEOUT_SEC,
    val totalTimeoutSec: Int = DEFAULT_TIMEOUT_SEC,
    val isCameraWakingUp: Boolean = false,
    val typicalConnectMs: Long? = null
) {
    fun isStepCompleted(step: ViewerConnectionStep): Boolean = currentStep.ordinal > step.ordinal

    fun isStepActive(step: ViewerConnectionStep): Boolean = currentStep == step

    fun stepDurationMs(step: ViewerConnectionStep): Long? = when (step) {
        ViewerConnectionStep.CONNECTING_NETWORK -> step1DurationMs
        ViewerConnectionStep.REACHING_CAMERA -> step2DurationMs
        ViewerConnectionStep.ESTABLISHING_LINK -> step3DurationMs
        ViewerConnectionStep.STARTING_VIDEO -> step4DurationMs
    }

    fun elapsedWaitSec(): Int = (totalTimeoutSec - remainingTimeoutSec).coerceAtLeast(0)

    fun shouldShowCountdown(): Boolean =
        currentStep == ViewerConnectionStep.REACHING_CAMERA &&
            (elapsedWaitSec() >= COUNTDOWN_REVEAL_AFTER_SEC || attempt > 1)

    fun shouldShowSlowHint(): Boolean =
        currentStep == ViewerConnectionStep.REACHING_CAMERA &&
            !isCameraWakingUp &&
            elapsedWaitSec() >= SLOW_HINT_AFTER_SEC

    fun timeoutProgressFraction(): Float {
        if (totalTimeoutSec <= 0) return 0f
        return remainingTimeoutSec.coerceIn(0, totalTimeoutSec).toFloat() / totalTimeoutSec.toFloat()
    }

    companion object {
        const val DEFAULT_TIMEOUT_SEC = 15
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val OFFER_RETRY_INTERVAL_MS = 3_000L
        const val COUNTDOWN_REVEAL_AFTER_SEC = 2
        const val SLOW_HINT_AFTER_SEC = 5
        const val FIRST_FRAME_FALLBACK_TIMEOUT_MS = 1_500L

        fun formatDurationSec(durationMs: Long): String {
            val clampedMs = durationMs.coerceAtLeast(100L)
            return String.format(java.util.Locale.US, "%.1f", clampedMs / 1000.0)
        }
    }
}

/**
 * Control commands sent over WebRTC DataChannel.
 */
enum class NightModeSetting {
    AUTO,
    NIGHT,
    NORMAL
}

enum class GimbalSpeedPreset(val dps: Float) {
    SLOW(15f),
    MEDIUM(40f),
    FAST(80f);

    companion object {
        fun fromWire(value: String?): GimbalSpeedPreset? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

sealed class ControlCommand {
    data class Torch(val enabled: Boolean) : ControlCommand()
    data class TorchReport(val enabled: Boolean) : ControlCommand()
    object PttStart : ControlCommand()
    object PttStop : ControlCommand()
    data class Rename(val name: String) : ControlCommand()
    data class Battery(val percentage: Int, val isCharging: Boolean) : ControlCommand()
    object QueryBattery : ControlCommand()
    data class SetNightMode(val mode: String) : ControlCommand()
    data class NightModeReport(val mode: String, val isNightActive: Boolean) : ControlCommand()
    data class FpsReport(val fps: Int) : ControlCommand()
    data class GimbalMove(val yaw: Float, val pitch: Float, val speed: String? = null) : ControlCommand()
    object GimbalStop : ControlCommand()
    object GimbalRecenter : ControlCommand()
    object GimbalSetHome : ControlCommand()
    object GimbalGoHome : ControlCommand()
    object GimbalCancel : ControlCommand()
    data class GimbalStatus(
        val available: Boolean,
        val state: String,
        val pan: Float? = null,
        val pitch: Float? = null,
        val bat: Int? = null,
        val asleep: Boolean = false,
        val handleActive: Boolean = false,
        val autoOp: String = AUTO_OP_NONE,
        val hasHome: Boolean = false,
        val homePan: Float? = null,
        val homePitch: Float? = null,
        val speed: String = GimbalSpeedPreset.MEDIUM.name,
        val busy: Boolean = false,
        val error: String? = null
    ) : ControlCommand() {
        companion object {
            const val STATE_UNAVAILABLE = "UNAVAILABLE"
            const val STATE_DISCONNECTED = "DISCONNECTED"
            const val STATE_CONNECTING = "CONNECTING"
            const val STATE_CONNECTED = "CONNECTED"
            const val STATE_ERROR = "ERROR"

            const val AUTO_OP_NONE = "NONE"
            const val AUTO_OP_RECENTER = "RECENTER"
            const val AUTO_OP_GO_HOME = "GO_HOME"

            const val ERROR_SHARED_APP = "SHARED_APP"
            const val ERROR_BT_OFF = "BT_OFF"
            const val ERROR_PERMISSION = "PERMISSION"
            const val ERROR_CONNECT_FAILED = "CONNECT_FAILED"
            const val ERROR_RECENTER_FAILED = "RECENTER_FAILED"
            const val ERROR_SET_HOME_FAILED = "SET_HOME_FAILED"
            const val ERROR_GO_HOME_FAILED = "GO_HOME_FAILED"
            const val ERROR_NO_HOME = "NO_HOME"

            val VALID_STATES = setOf(
                STATE_UNAVAILABLE, STATE_DISCONNECTED, STATE_CONNECTING, STATE_CONNECTED, STATE_ERROR
            )
            val VALID_AUTO_OPS = setOf(AUTO_OP_NONE, AUTO_OP_RECENTER, AUTO_OP_GO_HOME)
            val VALID_ERRORS = setOf(
                ERROR_SHARED_APP, ERROR_BT_OFF, ERROR_PERMISSION, ERROR_CONNECT_FAILED,
                ERROR_RECENTER_FAILED, ERROR_SET_HOME_FAILED, ERROR_GO_HOME_FAILED, ERROR_NO_HOME
            )
        }
    }

    fun toJson(): String {
        val json = JSONObject()
        when (this) {
            is Torch -> {
                json.put("cmd", "TORCH")
                json.put("enabled", enabled)
            }
            is TorchReport -> {
                json.put("cmd", "TORCH_REPORT")
                json.put("enabled", enabled)
            }
            is PttStart -> json.put("cmd", "PTT_START")
            is PttStop -> json.put("cmd", "PTT_STOP")
            is Rename -> {
                json.put("cmd", "RENAME")
                json.put("name", name)
            }
            is Battery -> {
                json.put("cmd", "BATTERY")
                json.put("pct", percentage)
                json.put("charging", isCharging)
            }
            is QueryBattery -> json.put("cmd", "QUERY_BATTERY")
            is SetNightMode -> {
                json.put("cmd", "SET_NIGHT_MODE")
                json.put("mode", mode)
            }
            is NightModeReport -> {
                json.put("cmd", "NIGHT_MODE_REPORT")
                json.put("mode", mode)
                json.put("active", isNightActive)
            }
            is FpsReport -> {
                json.put("cmd", "FPS_REPORT")
                json.put("fps", fps)
            }
            is GimbalMove -> {
                json.put("cmd", "GIMBAL_MOVE")
                json.put("yaw", roundTo(yaw, 1000f).toDouble())
                json.put("pitch", roundTo(pitch, 1000f).toDouble())
                speed?.takeIf { it in VALID_GIMBAL_SPEEDS }?.let { json.put("speed", it) }
            }
            is GimbalStop -> json.put("cmd", "GIMBAL_STOP")
            is GimbalRecenter -> json.put("cmd", "GIMBAL_RECENTER")
            is GimbalSetHome -> json.put("cmd", "GIMBAL_SET_HOME")
            is GimbalGoHome -> json.put("cmd", "GIMBAL_GO_HOME")
            is GimbalCancel -> json.put("cmd", "GIMBAL_CANCEL")
            is GimbalStatus -> {
                json.put("cmd", "GIMBAL_STATUS")
                json.put("available", available)
                json.put("state", state)
                pan?.takeIf { it.isFinite() }?.let { json.put("pan", roundTo(it, 10f).toDouble()) }
                pitch?.takeIf { it.isFinite() }?.let { json.put("pitch", roundTo(it, 10f).toDouble()) }
                bat?.takeIf { it in 0..100 }?.let { json.put("bat", it) }
                json.put("asleep", asleep)
                json.put("handleActive", handleActive)
                json.put("autoOp", autoOp)
                json.put("hasHome", hasHome)
                homePan?.takeIf { it.isFinite() }?.let { json.put("homePan", roundTo(it, 10f).toDouble()) }
                homePitch?.takeIf { it.isFinite() }?.let { json.put("homePitch", roundTo(it, 10f).toDouble()) }
                json.put("speed", speed)
                json.put("busy", busy)
                error?.takeIf { it in GimbalStatus.VALID_ERRORS }?.let { json.put("error", it) }
            }
        }
        return json.toString()
    }

    companion object {
        private val VALID_NIGHT_MODES = setOf("AUTO", "NIGHT", "NORMAL")
        private val VALID_GIMBAL_SPEEDS = setOf("SLOW", "MEDIUM", "FAST")

        private fun roundTo(value: Float, scale: Float): Float =
            kotlin.math.round(value * scale) / scale

        private fun optFiniteDouble(json: JSONObject, key: String, min: Double, max: Double): Float? {
            if (!json.has(key) || json.isNull(key)) return null
            val raw = json.optDouble(key, Double.NaN)
            if (!raw.isFinite() || raw < min || raw > max) return null
            return raw.toFloat()
        }

        fun fromJson(jsonStr: String): ControlCommand? {
            if (jsonStr.length > ProtocolV2.MAX_DATACHANNEL_BYTES ||
                jsonStr.toByteArray(Charsets.UTF_8).size > ProtocolV2.MAX_DATACHANNEL_BYTES
            ) {
                return null
            }
            return try {
                val json = JSONObject(jsonStr)
                when (json.getString("cmd")) {
                    "TORCH" -> Torch(enabled = json.getBoolean("enabled"))
                    "TORCH_REPORT" -> TorchReport(enabled = json.getBoolean("enabled"))
                    "PTT_START" -> PttStart
                    "PTT_STOP" -> PttStop
                    "RENAME" -> {
                        val rawName = json.getString("name")
                        if (rawName.isBlank() || rawName.length > 256) return null
                        Rename(name = rawName)
                    }
                    "BATTERY" -> {
                        val pct = json.getInt("pct")
                        if (pct !in 0..100) return null
                        Battery(
                            percentage = pct,
                            isCharging = json.optBoolean("charging", false)
                        )
                    }
                    "QUERY_BATTERY" -> QueryBattery
                    "SET_NIGHT_MODE" -> {
                        val mode = json.getString("mode")
                        if (mode !in VALID_NIGHT_MODES) return null
                        SetNightMode(mode = mode)
                    }
                    "NIGHT_MODE_REPORT" -> {
                        val mode = json.getString("mode")
                        if (mode !in VALID_NIGHT_MODES) return null
                        NightModeReport(
                            mode = mode,
                            isNightActive = json.optBoolean("active", false)
                        )
                    }
                    "FPS_REPORT" -> {
                        val fps = json.getInt("fps")
                        if (fps !in 0..240) return null
                        FpsReport(fps = fps)
                    }
                    "GIMBAL_MOVE" -> {
                        val yaw = optFiniteDouble(json, "yaw", -1.0, 1.0) ?: return null
                        val pitch = optFiniteDouble(json, "pitch", -1.0, 1.0) ?: return null
                        val speed = if (json.has("speed") && !json.isNull("speed")) {
                            val s = json.optString("speed", "")
                            if (s !in VALID_GIMBAL_SPEEDS) return null
                            s
                        } else null
                        GimbalMove(yaw = yaw, pitch = pitch, speed = speed)
                    }
                    "GIMBAL_STOP" -> GimbalStop
                    "GIMBAL_RECENTER" -> GimbalRecenter
                    "GIMBAL_SET_HOME" -> GimbalSetHome
                    "GIMBAL_GO_HOME" -> GimbalGoHome
                    "GIMBAL_CANCEL" -> GimbalCancel
                    "GIMBAL_STATUS" -> {
                        val available = json.getBoolean("available")
                        val state = json.getString("state")
                        if (state !in GimbalStatus.VALID_STATES) return null
                        val pan = if (json.has("pan") && !json.isNull("pan")) {
                            optFiniteDouble(json, "pan", -180.0, 180.0) ?: return null
                        } else null
                        val pitch = if (json.has("pitch") && !json.isNull("pitch")) {
                            optFiniteDouble(json, "pitch", -180.0, 180.0) ?: return null
                        } else null
                        val bat = if (json.has("bat") && !json.isNull("bat")) {
                            val b = json.optInt("bat", -1)
                            if (b !in 0..100) return null
                            b
                        } else null
                        val autoOp = if (json.has("autoOp") && !json.isNull("autoOp")) {
                            json.optString("autoOp", "")
                        } else GimbalStatus.AUTO_OP_NONE
                        if (autoOp !in GimbalStatus.VALID_AUTO_OPS) return null
                        val homePan = if (json.has("homePan") && !json.isNull("homePan")) {
                            optFiniteDouble(json, "homePan", -180.0, 180.0) ?: return null
                        } else null
                        val homePitch = if (json.has("homePitch") && !json.isNull("homePitch")) {
                            optFiniteDouble(json, "homePitch", -180.0, 180.0) ?: return null
                        } else null
                        val speed = if (json.has("speed") && !json.isNull("speed")) {
                            json.optString("speed", "")
                        } else GimbalSpeedPreset.MEDIUM.name
                        if (speed !in VALID_GIMBAL_SPEEDS) return null
                        val error = if (json.has("error") && !json.isNull("error")) {
                            val e = json.optString("error", "")
                            if (e !in GimbalStatus.VALID_ERRORS) return null
                            e
                        } else null
                        GimbalStatus(
                            available = available,
                            state = state,
                            pan = pan,
                            pitch = pitch,
                            bat = bat,
                            asleep = json.optBoolean("asleep", false),
                            handleActive = json.optBoolean("handleActive", false),
                            autoOp = autoOp,
                            hasHome = json.optBoolean("hasHome", false),
                            homePan = homePan,
                            homePitch = homePitch,
                            speed = speed,
                            busy = json.optBoolean("busy", false),
                            error = error
                        )
                    }
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Log entry for diagnostics.
 */
enum class LogLevel {
    DEBUG, INFO, WARN, ERROR
}

data class LogEntry(
    val timestamp: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
    val elapsedMs: Long = 0L,
    val thread: String = ""
) {
    fun format(): String {
        val time = FORMATTER.format(java.time.Instant.ofEpochMilli(timestamp))
        val rel = String.format(java.util.Locale.US, "%.1fs", elapsedMs / 1000.0)
        val threadPart = if (thread.isEmpty()) "" else " {$thread}"
        return "[$time +$rel] [${level.name}] [$tag]$threadPart $message"
    }

    companion object {
        private val FORMATTER = java.time.format.DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .withZone(java.time.ZoneId.systemDefault())
    }
}
