package com.a0soft.gphone.camonitor.model

import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.PairingPayload
import com.a0soft.gphone.camonitor.data.model.SignalingEnvelope
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import org.junit.Assert.*
import org.junit.Test

class ModelSerializationTest {

    private val validSecret = "0123456789abcdef0123456789abcdef"
    private val validPkHash = "AbCdEfGhIjKlMnOpQrStUv"
    private val validSid = "0123456789abcdef"

    @Test
    fun testPairingPayloadSerializationAndDeserialization() {
        val original = PairingPayload(
            ver = 2,
            deviceId = "device-12345",
            name = "Living Room Cam",
            secret = validSecret,
            pkHash = validPkHash
        )

        val jsonStr = original.toJson()
        val parsed = PairingPayload.fromJson(jsonStr)

        assertNotNull(parsed)
        assertEquals(original.ver, parsed?.ver)
        assertEquals(original.deviceId, parsed?.deviceId)
        assertEquals(original.name, parsed?.name)
        assertEquals(original.secret, parsed?.secret)
        assertEquals(original.pkHash, parsed?.pkHash)
        assertNull(parsed?.broker)
    }

    @Test
    fun testPairingPayloadWithCustomBrokerSerialization() {
        val original = PairingPayload(
            ver = 2,
            deviceId = "device-12345",
            name = "Living Room Cam",
            secret = validSecret,
            pkHash = validPkHash,
            broker = "broker.hivemq.com"
        )

        val jsonStr = original.toJson()
        val parsed = PairingPayload.fromJson(jsonStr)

        assertNotNull(parsed)
        assertEquals("broker.hivemq.com", parsed?.broker)
    }

    @Test
    fun testSignalingEnvelopeV2ZeroMetadataSerialization() {
        val original = SignalingEnvelope(
            version = ProtocolV2.PROTOCOL_VERSION,
            timestamp = 1728723600000L,
            nonce = "0123456789abcdef0123456789abcdef",
            iv = "iv123",
            ciphertext = "cipher123",
            tag = "tag123",
            signature = "sig123"
        )

        val jsonStr = original.toJson()
        assertFalse("v2 envelope must not include senderId", jsonStr.contains("senderId"))
        assertFalse("v2 envelope must not include recipientId", jsonStr.contains("recipientId"))

        val parsed = SignalingEnvelope.fromJson(jsonStr)
        assertNotNull(parsed)
        assertEquals(2, parsed?.version)
        assertEquals(original.timestamp, parsed?.timestamp)
        assertEquals(original.nonce, parsed?.nonce)
        assertEquals(original.iv, parsed?.iv)
        assertEquals(original.ciphertext, parsed?.ciphertext)
        assertEquals(original.tag, parsed?.tag)
        assertEquals(original.signature, parsed?.signature)

        // v1 envelope or bad nonce must be rejected
        assertNull(SignalingEnvelope.fromJson("""{"v":1,"ts":1,"n":"${"0".repeat(32)}","iv":"a","ct":"b","tag":"c","sig":"d"}"""))
        assertNull(SignalingEnvelope.fromJson("""{"v":2,"ts":1,"n":"short","iv":"a","ct":"b","tag":"c","sig":"d"}"""))
    }

    @Test
    fun testSignalingMessageV2SessionIdSerialization() {
        val offer = SignalingMessage.Offer(sdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1", sid = validSid)
        val parsedOffer = SignalingMessage.fromJson(offer.toJson()) as? SignalingMessage.Offer
        assertNotNull(parsedOffer)
        assertEquals(offer.sdp, parsedOffer?.sdp)
        assertEquals(validSid, parsedOffer?.sid)

        // Missing sid must be rejected
        assertNull(SignalingMessage.fromJson("""{"type":"OFFER","sdp":"v=0"}"""))

        val reject = SignalingMessage.Reject(reason = "MAX_CAPACITY", sid = validSid)
        val parsedReject = SignalingMessage.fromJson(reject.toJson()) as? SignalingMessage.Reject
        assertNotNull(parsedReject)
        assertEquals("MAX_CAPACITY", parsedReject?.reason)
        assertEquals(validSid, parsedReject?.sid)

        val answerWithoutName = SignalingMessage.Answer(sdp = "v=0\r\nsdp-content", sid = validSid)
        val parsedAnswerWithoutName = SignalingMessage.fromJson(answerWithoutName.toJson()) as? SignalingMessage.Answer
        assertNotNull(parsedAnswerWithoutName)
        assertEquals(answerWithoutName.sdp, parsedAnswerWithoutName?.sdp)
        assertEquals(validSid, parsedAnswerWithoutName?.sid)
        assertNull(parsedAnswerWithoutName?.cameraName)

        val answerWithName = SignalingMessage.Answer(sdp = "v=0\r\nsdp-content", sid = validSid, cameraName = "Kitchen Cam", fps = 24)
        val parsedAnswerWithName = SignalingMessage.fromJson(answerWithName.toJson()) as? SignalingMessage.Answer
        assertNotNull(parsedAnswerWithName)
        assertEquals("Kitchen Cam", parsedAnswerWithName?.cameraName)
        assertEquals(24, parsedAnswerWithName?.fps)

        val wakingWithName = SignalingMessage.CameraWaking(sid = validSid, cameraName = "Baby Room Cam")
        val parsedWakingWithName = SignalingMessage.fromJson(wakingWithName.toJson()) as? SignalingMessage.CameraWaking
        assertNotNull(parsedWakingWithName)
        assertEquals("Baby Room Cam", parsedWakingWithName?.cameraName)
        assertEquals(validSid, parsedWakingWithName?.sid)

        val ice = SignalingMessage.IceCandidate(sdpMid = "0", sdpMLineIndex = 0, sdp = "candidate:1", sid = validSid)
        val parsedIce = SignalingMessage.fromJson(ice.toJson()) as? SignalingMessage.IceCandidate
        assertNotNull(parsedIce)
        assertEquals(validSid, parsedIce?.sid)
    }

    @Test
    fun testControlCommandParsingAndSecurityBounds() {
        val torchOn = ControlCommand.Torch(enabled = true)
        assertEquals(torchOn, ControlCommand.fromJson(torchOn.toJson()))
        assertEquals(ControlCommand.PttStart, ControlCommand.fromJson(ControlCommand.PttStart.toJson()))
        assertEquals(ControlCommand.Rename("Nursery Cam"), ControlCommand.fromJson(ControlCommand.Rename("Nursery Cam").toJson()))
        assertEquals(ControlCommand.Battery(85, true), ControlCommand.fromJson(ControlCommand.Battery(85, true).toJson()))
        assertEquals(ControlCommand.QueryBattery, ControlCommand.fromJson(ControlCommand.QueryBattery.toJson()))
        assertEquals(ControlCommand.SetNightMode("NIGHT"), ControlCommand.fromJson(ControlCommand.SetNightMode("NIGHT").toJson()))
        assertEquals(ControlCommand.NightModeReport("AUTO", true), ControlCommand.fromJson(ControlCommand.NightModeReport("AUTO", true).toJson()))
        assertEquals(ControlCommand.FpsReport(24), ControlCommand.fromJson(ControlCommand.FpsReport(24).toJson()))
        assertEquals(ControlCommand.TorchReport(true), ControlCommand.fromJson(ControlCommand.TorchReport(true).toJson()))

        // Security bounds checks
        assertNull("Oversized >4KB DataChannel command must be rejected", ControlCommand.fromJson("""{"cmd":"RENAME","name":"${"a".repeat(ProtocolV2.MAX_DATACHANNEL_BYTES + 10)}"}"""))
        assertNull("Empty rename must be rejected", ControlCommand.fromJson("""{"cmd":"RENAME","name":""}"""))
        assertNull("Whitespace-only rename must be rejected", ControlCommand.fromJson("""{"cmd":"RENAME","name":"   \t\n  "}"""))
        assertNull("Rename >256 chars must be rejected", ControlCommand.fromJson("""{"cmd":"RENAME","name":"${"a".repeat(257)}"}"""))
        assertNull("Battery pct < 0 must be rejected", ControlCommand.fromJson("""{"cmd":"BATTERY","pct":-1,"charging":false}"""))
        assertNull("Battery pct > 100 must be rejected", ControlCommand.fromJson("""{"cmd":"BATTERY","pct":101,"charging":false}"""))
        assertNull("FPS < 0 must be rejected", ControlCommand.fromJson("""{"cmd":"FPS_REPORT","fps":-1}"""))
        assertNull("FPS > 240 must be rejected", ControlCommand.fromJson("""{"cmd":"FPS_REPORT","fps":241}"""))
        assertNull("Invalid night mode enum must be rejected", ControlCommand.fromJson("""{"cmd":"SET_NIGHT_MODE","mode":"TURBO"}"""))
        assertNull("Invalid night report enum must be rejected", ControlCommand.fromJson("""{"cmd":"NIGHT_MODE_REPORT","mode":"X","active":true}"""))
        assertNull("Non-boolean torch enabled must be rejected", ControlCommand.fromJson("""{"cmd":"TORCH","enabled":"yes"}"""))
    }

    @Test
    fun testSelectClosestSupportedFpsRange() {
        val pixel6Pairs = listOf(Pair(15, 15), Pair(15, 30), Pair(30, 30), Pair(15, 60), Pair(60, 60))
        assertEquals(Pair(15, 15), com.a0soft.gphone.camonitor.data.camera.CameraXVideoCapturer.selectClosestFps(pixel6Pairs, targetFps = 20))

        val pixel8Pairs = listOf(Pair(15, 15), Pair(15, 24), Pair(24, 24), Pair(15, 30), Pair(24, 30), Pair(30, 30), Pair(15, 60), Pair(60, 60))
        assertEquals(Pair(15, 24), com.a0soft.gphone.camonitor.data.camera.CameraXVideoCapturer.selectClosestFps(pixel8Pairs, targetFps = 20))
    }

    @Test
    fun testBatteryHelperFormatPercentage() {
        assertEquals("85%⚡", com.a0soft.gphone.camonitor.ui.common.BatteryHelper.formatPercentage(com.a0soft.gphone.camonitor.ui.common.BatteryInfo(85, true)))
        assertEquals("42%", com.a0soft.gphone.camonitor.ui.common.BatteryHelper.formatPercentage(com.a0soft.gphone.camonitor.ui.common.BatteryInfo(42, false)))
        assertEquals("--%", com.a0soft.gphone.camonitor.ui.common.BatteryHelper.formatPercentage(null))
        assertEquals("--%", com.a0soft.gphone.camonitor.ui.common.BatteryHelper.formatPercentage(com.a0soft.gphone.camonitor.ui.common.BatteryInfo(-1, false)))
    }

    @Test
    fun testLogEntryFormat() {
        val entry = com.a0soft.gphone.camonitor.data.model.LogEntry(
            timestamp = 1731039280123L,
            level = com.a0soft.gphone.camonitor.data.model.LogLevel.INFO,
            tag = "WebRtcManager",
            message = "ICE connection state changed: CONNECTED",
            elapsedMs = 12345L,
            thread = "webrtc-signaling"
        )
        val formatted = entry.format()
        assertTrue(formatted.contains("+12.3s"))
        assertTrue(formatted.contains("[INFO]"))
        assertTrue(formatted.contains("[WebRtcManager]"))
    }
}
