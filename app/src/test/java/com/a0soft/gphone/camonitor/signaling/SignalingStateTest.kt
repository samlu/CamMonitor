package com.a0soft.gphone.camonitor.signaling

import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.signaling.MqttSignalingClient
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
}
