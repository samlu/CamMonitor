package com.a0soft.gphone.camonitor

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.signaling.MqttSignalingClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SignalingClientInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = CamMonitorApp.instance
    private val securityRepo get() = app.securityRepository

    @Before
    fun setUp() {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.INTERNET")
    }

    @Test
    fun testSignalingClientConnectsAndDisconnectsOverTlsPrimaryBroker() = runBlocking {
        val testClient = MqttSignalingClient(securityRepo, context)
        try {
            val started = testClient.startListening(preferredBrokerHost = MqttSignalingClient.PRIMARY_BROKER_HOST)
            assertTrue("startListening should initiate connection", started)

            val connected = withTimeoutOrNull(20_000L) {
                testClient.isConnectedFlow.first { it }
            }
            assertTrue("Signaling client should connect to primary broker via TLS+SNI", connected == true)
            assertEquals(MqttSignalingClient.PRIMARY_BROKER_HOST, testClient.activeBrokerHostFlow.value)

            testClient.stopListening()
            val disconnected = withTimeoutOrNull(10_000L) {
                testClient.isConnectedFlow.first { !it }
            }
            assertNotNull("Signaling client should transition to disconnected", disconnected)
            assertFalse("Signaling client isConnectedFlow should be false", testClient.isConnectedFlow.value)
        } finally {
            testClient.close()
        }
    }

    @Test
    fun testSignalingClientConnectsOverTlsSecondaryBrokerWithSni() = runBlocking {
        val testClient = MqttSignalingClient(securityRepo, context)
        try {
            val started = testClient.startListening(preferredBrokerHost = MqttSignalingClient.SECONDARY_BROKER_HOST)
            assertTrue("startListening on secondary broker should succeed", started)

            val connected = withTimeoutOrNull(20_000L) {
                testClient.isConnectedFlow.first { it }
            }
            assertTrue("Signaling client should connect to secondary broker (EMQX) via TLS+SNI", connected == true)
            assertEquals(MqttSignalingClient.SECONDARY_BROKER_HOST, testClient.activeBrokerHostFlow.value)

            testClient.stopListening()
        } finally {
            testClient.close()
        }
    }

    @Test
    fun testSignalingClientSendV2EncryptedOffer() = runBlocking {
        val testClient = MqttSignalingClient(securityRepo, context)
        try {
            testClient.startListening()
            val isConnected = withTimeoutOrNull(20_000L) {
                testClient.isConnectedFlow.first { it }
            }
            assertTrue("Signaling client should be connected before sending", isConnected == true)

            val peerKeyPair = CryptoUtils.generateSoftwareEcKeyPair()
            val peerDevice = PairedDevice(
                deviceId = "test-peer-" + UUID.randomUUID().toString().take(8),
                name = "Test Peer",
                publicKeyBase64 = CryptoUtils.publicKeyToBase64(peerKeyPair.public),
                pairedTimestamp = System.currentTimeMillis(),
                role = PairedDevice.ROLE_CAMERA
            )

            val offer = SignalingMessage.Offer(
                sdp = "v=0\r\no=- 123456 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n",
                sid = CryptoUtils.generateSessionId()
            )
            val sent = testClient.sendPairedMessage(peerDevice, offer)
            assertTrue("sendPairedMessage should succeed over TLS to MQTT broker", sent)

            testClient.stopListening()
        } finally {
            testClient.close()
        }
    }
}
