package com.a0soft.gphone.camonitor

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.model.ViewerConnectionProgress
import com.a0soft.gphone.camonitor.data.model.ViewerConnectionStep
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.ProtocolV2
import com.a0soft.gphone.camonitor.ui.common.BatteryHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class DeviceConnectionInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = CamMonitorApp.instance
    private val securityRepo get() = app.securityRepository
    private val signalingClient get() = app.signalingClient
    private val webRtcManager get() = app.webRtcManager
    private val torchManager get() = app.torchManager

    @Before
    fun setUp() {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.CAMERA")
        uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        }
        if (Build.VERSION.SDK_INT >= 37) {
            uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.ACCESS_LOCAL_NETWORK")
        }
        Thread.sleep(300)
    }

    @Test
    fun testLiveDeviceHardwareAndBatteryReporting() {
        val bInfo = BatteryHelper.getBatteryInfo(context)
        assertNotNull("Battery info must not be null", bInfo)
        assertTrue("Battery percentage must be in valid range or -1", bInfo.percentage in -1..100)

        val torchAvailable = torchManager.hasFlash
        if (torchAvailable) {
            torchManager.setTorch(true)
            Thread.sleep(200)
            assertTrue("Torch state should report on", torchManager.isTorchOn.value)
            torchManager.setTorch(false)
            Thread.sleep(200)
            assertFalse("Torch state should report off", torchManager.isTorchOn.value)
        }
    }

    @Test
    fun testLiveV2IdentityAndEndToEndWebRtcIfPaired() = runBlocking {
        // Verify Protocol v2 KeyStore identity & pkHash integrity on real device
        assertTrue("Device ID must be generated", securityRepo.getDeviceId().isNotBlank())
        assertTrue(
            "Device pkHash must match v2 base64url 22-char format",
            ProtocolV2.PK_HASH_REGEX.matches(securityRepo.getDevicePublicKeyHash())
        )

        val pairedCameras = securityRepo.getPairedCameras()
        if (pairedCameras.isEmpty()) {
            android.util.Log.i("DeviceConnectionTest", "No v2 paired camera on this device; skipping live E2E peer stream test")
            return@runBlocking
        }

        val targetCamera = pairedCameras.first()
        android.util.Log.i("DeviceConnectionTest", "Testing live v2 connection to paired camera: ${targetCamera.name} (${targetCamera.deviceId})")

        val started = signalingClient.startListening(preferredBrokerHost = targetCamera.broker)
        assertTrue("Signaling client startListening should return true", started)

        val isConnected = withTimeoutOrNull(20_000L) {
            signalingClient.isConnectedFlow.first { it }
        }
        assertTrue("Signaling client should connect to MQTT broker via TLS", isConnected == true)

        val attemptSid = CryptoUtils.generateSessionId()
        val localIceCandidates = mutableListOf<IceCandidate>()
        val connectionEstablished = CountDownLatch(1)
        val answerReceived = CountDownLatch(1)
        val batteryReceived = CountDownLatch(1)
        val torchReportReceived = CountDownLatch(1)
        val remoteBattery = AtomicReference<ControlCommand.Battery>()
        val remoteTorchState = AtomicBoolean(false)

        val pc = webRtcManager.createPeerConnection(targetCamera.deviceId) { candidate ->
            localIceCandidates.add(candidate)
            val iceMsg = SignalingMessage.IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp, sid = attemptSid)
            launch {
                signalingClient.sendPairedMessage(targetCamera, iceMsg)
            }
        }
        assertNotNull("PeerConnection must be created", pc)

        pc!!.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        val pttTrack = webRtcManager.startViewerAudioCapture()
        if (pttTrack != null) {
            pc.addTransceiver(pttTrack, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV))
        }

        webRtcManager.createDataChannelForSender(targetCamera.deviceId)

        val commandJob = launch {
            webRtcManager.dataChannelCommands.collect { (peerId, cmd) ->
                if (peerId == targetCamera.deviceId) {
                    when (cmd) {
                        is ControlCommand.Battery -> {
                            remoteBattery.set(cmd)
                            batteryReceived.countDown()
                        }
                        is ControlCommand.TorchReport -> {
                            remoteTorchState.set(cmd.enabled)
                            torchReportReceived.countDown()
                        }
                        else -> {}
                    }
                }
            }
        }

        val signalingJob = launch {
            signalingClient.incomingMessages.collect { (senderId, msg) ->
                if (senderId == targetCamera.deviceId) {
                    when (msg) {
                        is SignalingMessage.Answer -> {
                            if (msg.sid != attemptSid) return@collect
                            val answerDesc = SessionDescription(SessionDescription.Type.ANSWER, msg.sdp)
                            pc.setRemoteDescription(object : SdpObserver {
                                override fun onSetSuccess() {
                                    webRtcManager.drainRemoteIceCandidates(targetCamera.deviceId)
                                    answerReceived.countDown()
                                    launch {
                                        localIceCandidates.forEach { cand ->
                                            val iceMsg = SignalingMessage.IceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp, sid = attemptSid)
                                            signalingClient.sendPairedMessage(targetCamera, iceMsg)
                                        }
                                    }
                                }
                                override fun onSetFailure(s: String?) {}
                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                override fun onCreateFailure(p0: String?) {}
                            }, answerDesc)
                        }
                        is SignalingMessage.IceCandidate -> {
                            if (msg.sid != attemptSid) return@collect
                            val cand = IceCandidate(msg.sdpMid, msg.sdpMLineIndex, msg.sdp)
                            webRtcManager.addRemoteIceCandidate(targetCamera.deviceId, cand)
                        }
                        else -> {}
                    }
                }
            }
        }

        val offerDescRef = AtomicReference<SessionDescription>()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        offerDescRef.set(desc)
                        launch {
                            val offerMsg = SignalingMessage.Offer(desc.description, sid = attemptSid)
                            signalingClient.sendPairedMessage(targetCamera, offerMsg)
                        }
                    }
                    override fun onSetFailure(s: String?) {}
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, desc)
            }
            override fun onCreateFailure(s: String?) {}
            override fun onSetSuccess() {}
            override fun onSetFailure(s: String?) {}
        }, MediaConstraints())

        val retryJob = launch {
            while (isActive && answerReceived.count > 0) {
                delay(3000L)
                val offer = offerDescRef.get()
                if (offer != null && answerReceived.count > 0) {
                    signalingClient.sendPairedMessage(targetCamera, SignalingMessage.Offer(offer.description, sid = attemptSid))
                    localIceCandidates.forEach { cand ->
                        signalingClient.sendPairedMessage(
                            targetCamera,
                            SignalingMessage.IceCandidate(cand.sdpMid, cand.sdpMLineIndex, cand.sdp, sid = attemptSid)
                        )
                    }
                }
            }
        }

        val gotAnswer = withContext(Dispatchers.IO) { answerReceived.await(25, TimeUnit.SECONDS) }
        retryJob.cancel()
        assertTrue("Live camera must answer SDP offer within 25s", gotAnswer)

        val connJob = launch {
            webRtcManager.connectionState.collect { state ->
                if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                    connectionEstablished.countDown()
                }
            }
        }

        val isLive = withContext(Dispatchers.IO) { connectionEstablished.await(20, TimeUnit.SECONDS) }
        assertTrue("Live WebRTC connection must reach CONNECTED state", isLive)

        securityRepo.recordConnectDurationMs(targetCamera.deviceId, 1150L)
        val typicalMs = securityRepo.getTypicalConnectDurationMs(targetCamera.deviceId)
        assertNotNull("Typical connect duration should be stored for paired camera", typicalMs)
        assertTrue("Typical connect duration must be within valid bounds", typicalMs!! in 100L..30_000L)

        val progress = ViewerConnectionProgress(
            currentStep = ViewerConnectionStep.STARTING_VIDEO,
            step1DurationMs = 150L,
            step2DurationMs = 400L,
            step3DurationMs = 300L,
            typicalConnectMs = typicalMs
        )
        assertTrue(progress.isStepCompleted(ViewerConnectionStep.CONNECTING_NETWORK))
        assertTrue(progress.isStepActive(ViewerConnectionStep.STARTING_VIDEO))

        delay(1000L)
        webRtcManager.sendDataChannelCommand(targetCamera.deviceId, ControlCommand.QueryBattery)
        val gotBattery = withContext(Dispatchers.IO) { batteryReceived.await(10, TimeUnit.SECONDS) }
        assertTrue("Must receive Battery report from live camera", gotBattery)
        assertTrue("Battery percentage must be valid", remoteBattery.get().percentage in 0..100)

        webRtcManager.sendDataChannelCommand(targetCamera.deviceId, ControlCommand.Torch(true))
        val gotTorch = withContext(Dispatchers.IO) { torchReportReceived.await(10, TimeUnit.SECONDS) }
        assertTrue("Must receive TorchReport response from live camera", gotTorch)

        webRtcManager.sendDataChannelCommand(targetCamera.deviceId, ControlCommand.PttStart)
        delay(500L)
        webRtcManager.sendDataChannelCommand(targetCamera.deviceId, ControlCommand.PttStop)

        connJob.cancel()
        signalingJob.cancel()
        commandJob.cancel()
        webRtcManager.closePeer(targetCamera.deviceId)
        webRtcManager.stopViewerAudioCapture()
        signalingClient.stopListening()
    }
}
