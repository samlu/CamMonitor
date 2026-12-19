package com.a0soft.gphone.camonitor.signaling

import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import com.a0soft.gphone.camonitor.data.signaling.MqttSignalingClient
import com.a0soft.gphone.camonitor.data.signaling.SignalingLifecycleGate
import com.a0soft.gphone.camonitor.data.webrtc.PeerConnectionStateEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.PeerConnection

@OptIn(ExperimentalCoroutinesApi::class)
class SignalingStateTest {

    @Test
    fun testAwaitConnectionReturnsFalseWhenDisconnectedAndFailsToReconnect() = runTest {
        val isConnectedFlow = MutableStateFlow(true)
        var physicalSocketConnected = false

        suspend fun awaitConnection(timeoutMs: Long = 1000L): Boolean {
            if (isConnectedFlow.value && physicalSocketConnected) return true
            isConnectedFlow.value = false
            return withTimeoutOrNull(timeoutMs) {
                isConnectedFlow.first { it }
            } ?: false
        }

        val result = awaitConnection(50L)
        assertFalse("Should fail connection when physical client is disconnected", result)
        assertFalse("State flow should reset to false", isConnectedFlow.value)
    }

    @Test
    fun testAwaitConnectionSucceedsWhenPhysicalSocketIsAlive() = runTest {
        val isConnectedFlow = MutableStateFlow(true)
        val physicalSocketConnected = true

        suspend fun awaitConnection(timeoutMs: Long = 1000L): Boolean {
            if (isConnectedFlow.value && physicalSocketConnected) return true
            isConnectedFlow.value = false
            return withTimeoutOrNull(timeoutMs) {
                isConnectedFlow.first { it }
            } ?: false
        }

        val result = awaitConnection(100L)
        assertTrue(result)
        assertTrue(isConnectedFlow.value)
    }

    @Test
    fun testOfferAndAnswerSerializationDuringStandbyWakeup() {
        val sid = "aabbccdd11223344"
        val offer = SignalingMessage.Offer(
            sdp = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=recvonly",
            sid = sid
        )
        val parsedOffer = SignalingMessage.fromJson(offer.toJson()) as? SignalingMessage.Offer
        assertNotNull(parsedOffer)
        assertEquals(offer.sdp, parsedOffer?.sdp)
        assertEquals(sid, parsedOffer?.sid)

        val answer = SignalingMessage.Answer(
            sdp = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly",
            sid = sid
        )
        val parsedAnswer = SignalingMessage.fromJson(answer.toJson()) as? SignalingMessage.Answer
        assertNotNull(parsedAnswer)
        assertEquals(answer.sdp, parsedAnswer?.sdp)
        assertEquals(sid, parsedAnswer?.sid)
    }

    @Test
    fun testReconnectionBackoffProgressionCapsAtFifteenSeconds() {
        var delayMs = 2000L
        val delays = mutableListOf<Long>()
        repeat(6) {
            delays.add(delayMs)
            delayMs = (delayMs * 2).coerceAtMost(15_000L)
        }
        assertEquals(listOf(2000L, 4000L, 8000L, 15000L, 15000L, 15000L), delays)
    }

    @Test
    fun testClientGenerationGuardsAgainstStaleDisconnectEvents() = runTest {
        var clientGeneration = 1L
        val isConnectedFlow = MutableStateFlow(true)

        fun onDisconnect(gen: Long) {
            if (gen == clientGeneration) {
                isConnectedFlow.value = false
            }
        }

        clientGeneration = 2L
        onDisconnect(1L)
        assertTrue("Late disconnect from old generation must not set connected to false", isConnectedFlow.value)
        onDisconnect(2L)
        assertFalse("Current generation disconnect must update connected state to false", isConnectedFlow.value)
    }

    @Test
    fun testBrokerTlsFailoverOrderAndSniPreservation() {
        assertEquals(8883, MqttSignalingClient.PRIMARY_BROKER_PORT)
        assertEquals("broker.hivemq.com", MqttSignalingClient.PRIMARY_BROKER_HOST)
        assertEquals(8883, MqttSignalingClient.SECONDARY_BROKER_PORT)
        assertEquals("broker.emqx.io", MqttSignalingClient.SECONDARY_BROKER_HOST)

        // Default order puts primary first
        val defaultOrder = MqttSignalingClient.resolveBrokerOrder(null).map { it.host }
        assertEquals(listOf("broker.hivemq.com", "broker.emqx.io"), defaultOrder)

        // Preferred secondary puts secondary first, primary as fallback
        val emqxFirst = MqttSignalingClient.resolveBrokerOrder("broker.emqx.io").map { it.host }
        assertEquals(listOf("broker.emqx.io", "broker.hivemq.com"), emqxFirst)

        // Untrusted host falls back to allowlisted default order
        val untrusted = MqttSignalingClient.resolveBrokerOrder("evil.example.com").map { it.host }
        assertEquals(listOf("broker.hivemq.com", "broker.emqx.io"), untrusted)

        // Alternate broker host toggles between HiveMQ and EMQX
        assertEquals("broker.emqx.io", MqttSignalingClient.alternateBrokerHost("broker.hivemq.com"))
        assertEquals("broker.hivemq.com", MqttSignalingClient.alternateBrokerHost("broker.emqx.io"))

        // buildSniSocketAddress MUST preserve canonical hostname for TLS SNI while binding exact IPv4 bytes
        val ipv4Bytes = byteArrayOf(35, 158.toByte(), 127, 156.toByte())
        val sockAddr = MqttSignalingClient.buildSniSocketAddress("broker.hivemq.com", ipv4Bytes, 8883)
        assertEquals("broker.hivemq.com", sockAddr.hostString)
        assertEquals("35.158.127.156", sockAddr.address.hostAddress)
        assertEquals(8883, sockAddr.port)
    }

    @Test
    fun testLifecycleGatePreventsDelayedStopFromKillingNextCameraStart() {
        val gate = SignalingLifecycleGate()

        // 1. User opens camera 1F
        val cam1StartEpoch = gate.beginStart()
        assertTrue(gate.isListeningWanted)
        assertTrue(gate.isStartStillActive(cam1StartEpoch))

        // 2. Concurrent ICE publish calls startListening on same broker -> must NOT churn epoch
        val concurrentEpoch = gate.beginStart(forceNewEpoch = false)
        assertEquals(cam1StartEpoch, concurrentEpoch)

        // 3. User taps BACK on 1F -> stopListeningAsync() bumps epoch synchronously
        val cam1StopEpoch = gate.beginStop()
        assertFalse(gate.isListeningWanted)
        assertFalse("1F in-flight connect must be invalidated by stop", gate.isStartStillActive(cam1StartEpoch))
        assertTrue("Disconnect should execute while no newer start exists", gate.shouldExecuteDisconnect(cam1StopEpoch))

        // 4. User immediately taps 4F BEFORE 1F's async disconnect acquires connectMutex
        val cam4StartEpoch = gate.beginStart()
        assertTrue(gate.isListeningWanted)
        assertTrue(gate.isStartStillActive(cam4StartEpoch))
        assertFalse(
            "1F's delayed stopListeningAsync must NOT disconnect 4F's session",
            gate.shouldExecuteDisconnect(cam1StopEpoch)
        )

        // 5. Broker switch / forceReconnect advances epoch and invalidates previous start
        val reconnectEpoch = gate.beginStart(forceNewEpoch = true)
        assertFalse(gate.isStartStillActive(cam4StartEpoch))
        assertTrue(gate.isStartStillActive(reconnectEpoch))

        // 6. After stop, checking current epoch for outbound awaitConnection/publish must stay stopped
        val finalStopEpoch = gate.beginStop()
        assertFalse(gate.isListeningWanted)
        assertFalse(gate.isStartStillActive(finalStopEpoch))
        assertTrue(gate.shouldExecuteDisconnect(finalStopEpoch))
    }

    @Test
    fun testPeerConnectionStateEventIsolatesPreviousCameraAndOldGenerations() {
        fun shouldAcceptEvent(
            event: PeerConnectionStateEvent,
            expectedPeerId: String,
            activeGeneration: Long
        ): Boolean =
            event.peerId == expectedPeerId &&
                event.generation != 0L &&
                event.generation == activeGeneration

        val staleCam1Failed = PeerConnectionStateEvent(
            peerId = "cam-1f",
            generation = 1L,
            state = PeerConnection.PeerConnectionState.FAILED
        )
        val resetState = PeerConnectionStateEvent(
            peerId = null,
            generation = 0L,
            state = PeerConnection.PeerConnectionState.NEW
        )
        val staleCam4OldGen = PeerConnectionStateEvent(
            peerId = "cam-4f",
            generation = 1L,
            state = PeerConnection.PeerConnectionState.DISCONNECTED
        )
        val currentCam4Connected = PeerConnectionStateEvent(
            peerId = "cam-4f",
            generation = 2L,
            state = PeerConnection.PeerConnectionState.CONNECTED
        )

        assertFalse(shouldAcceptEvent(staleCam1Failed, "cam-4f", 2L))
        assertFalse(shouldAcceptEvent(resetState, "cam-4f", 0L))
        assertFalse(shouldAcceptEvent(staleCam4OldGen, "cam-4f", 2L))
        assertTrue(shouldAcceptEvent(currentCam4Connected, "cam-4f", 2L))
    }

    @Test
    fun testLoopbackIceCandidateFilterRejectsLoopbackAndUnspecifiedAddresses() {
        val ipv4Loopback = "candidate:1 1 udp 2122129151 127.0.0.1 50942 typ host generation 0"
        val ipv4LoopbackAlt = "candidate:1 1 udp 2122129151 127.0.1.1 50942 typ host generation 0"
        val ipv6Loopback = "candidate:2 1 udp 2122202367 ::1 44380 typ host generation 0"
        val ipv4Unspecified = "candidate:3 1 udp 2122202367 0.0.0.0 44380 typ host generation 0"
        val ipv6Unspecified = "candidate:4 1 udp 2122202367 :: 44380 typ host generation 0"
        val ipv6ExpandedLoopback = "candidate:4 1 udp 2122202367 0:0:0:0:0:0:0:1 44380 typ host generation 0"
        val ipv6PaddedLoopback = "candidate:4 1 udp 2122202367 0000:0000:0000:0000:0000:0000:0000:0001 44380 typ host generation 0"
        val ipv6ExpandedUnspecified = "candidate:4 1 udp 2122202367 0:0:0:0:0:0:0:0 44380 typ host generation 0"
        val ipv4MappedLoopback = "candidate:4 1 udp 2122202367 ::ffff:127.0.0.1 44380 typ host generation 0"
        val ipv4MappedLoopbackExpanded = "candidate:4 1 udp 2122202367 0:0:0:0:0:ffff:127.0.1.1 44380 typ host generation 0"
        val ipv4MappedLoopbackHex = "candidate:4 1 udp 2122202367 ::FFFF:7f00:1 44380 typ host generation 0"
        val ipv4MappedUnspecified = "candidate:4 1 udp 2122202367 ::ffff:0.0.0.0 44380 typ host generation 0"
        val ipv4MappedUnspecifiedHex = "candidate:4 1 udp 2122202367 ::ffff:0:0 44380 typ host generation 0"
        val ipv4MappedLan = "candidate:4 1 udp 2122202367 ::ffff:192.168.1.50 44380 typ host generation 0"
        val malformedIpv6 = "candidate:4 1 udp 2122202367 1::2::3 44380 typ host generation 0"
        val lanHost = "candidate:5 1 udp 2122260223 192.168.100.107 55390 typ host generation 0"
        val srflx = "candidate:6 1 udp 1686052607 111.240.66.72 65253 typ srflx raddr 192.168.100.107 rport 55390"

        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4Loopback))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4LoopbackAlt))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv6Loopback))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4Unspecified))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv6Unspecified))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv6ExpandedLoopback))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv6PaddedLoopback))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv6ExpandedUnspecified))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4MappedLoopback))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4MappedLoopbackExpanded))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4MappedLoopbackHex))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4MappedUnspecified))
        assertTrue(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4MappedUnspecifiedHex))
        assertFalse(ProtocolV2.isDisallowedLoopbackIceCandidate(ipv4MappedLan))
        assertFalse(ProtocolV2.isDisallowedLoopbackIceCandidate(malformedIpv6))
        assertFalse(ProtocolV2.isDisallowedLoopbackIceCandidate(lanHost))
        assertFalse(ProtocolV2.isDisallowedLoopbackIceCandidate(srflx))
    }

    @Test
    fun testRemoteSdpStructuralValidatorEnforcesHeaderMediaAllowlistAndBounds() {
        val valid = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n" +
            "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n" +
            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"

        assertTrue(ProtocolV2.isValidRemoteSdp(valid))
        assertFalse(ProtocolV2.isValidRemoteSdp(""))
        assertFalse(ProtocolV2.isValidRemoteSdp("not-an-sdp"))
        assertFalse(ProtocolV2.isValidRemoteSdp("v=0\r\ns=-\r\n"))
        assertFalse(ProtocolV2.isValidRemoteSdp("v=0\r\nm=text 9 UDP 0\r\n"))
        assertFalse(
            ProtocolV2.isValidRemoteSdp(
                "v=0\r\nm=video 9 x\r\nm=audio 9 x\r\nm=application 9 x\r\nm=video 9 x\r\n"
            )
        )
        assertFalse(ProtocolV2.isValidRemoteSdp("v=0\r\nm=video 9 x\u0000\r\n"))
        assertFalse(
            ProtocolV2.isValidRemoteSdp("v=0\r\nm=video 9 x\r\n" + "a=x\r\n".repeat(ProtocolV2.MAX_SDP_LINES))
        )
        assertFalse(
            ProtocolV2.isValidRemoteSdp("v=0\r\nm=video 9 x\r\na=" + "x".repeat(ProtocolV2.MAX_SDP_CHARS))
        )
    }
}
