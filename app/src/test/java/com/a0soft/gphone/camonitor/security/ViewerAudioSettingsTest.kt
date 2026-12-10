package com.a0soft.gphone.camonitor.security

import com.a0soft.gphone.camonitor.data.model.NightModeSetting
import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.SignalingEnvelope
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.ActivePairingContext
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.SecurityRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyPair

class TestSecurityRepository : SecurityRepository {
    private var audioPlaybackEnabled: Boolean = false
    private val keyPair = CryptoUtils.generateSoftwareEcKeyPair()

    override fun getDeviceId(): String = "test-device-id"
    override fun getDeviceName(): String = "Test-Device"
    override fun setDeviceName(name: String) {}
    override fun getDevicePublicKeyBase64(): String = CryptoUtils.publicKeyToBase64(keyPair.public)
    override fun getKeyPair(): KeyPair = keyPair

    override fun generatePairingOtp(): String = CryptoUtils.generateOtp()
    override fun setActiveCameraPairingOtp(otp: String) {}
    override fun setActiveViewerPairingContext(otp: String, expectedPaDeviceId: String, expectedPaPkHash: String) {}
    override fun getActivePairingContext(): ActivePairingContext? = null
    override fun clearPairingContext() {}

    override fun getPairedDevices(): List<PairedDevice> = emptyList()
    override fun addPairedDevice(device: PairedDevice, maxLimit: Int): Boolean = true
    override fun removePairedDevice(deviceId: String, role: String?) {}
    override fun isDeviceWhitelisted(deviceId: String, role: String?): Boolean = true
    override fun getPairedDevice(deviceId: String, role: String?): PairedDevice? = null

    override fun createE2eeEnvelope(
        recipientId: String,
        plaintextJson: String,
        encKey: ByteArray,
        timestampOverride: Long?
    ): SignalingEnvelope = throw UnsupportedOperationException()

    override fun createPairRequestEnvelope(
        paDeviceId: String,
        plaintextJson: String,
        otpReqKey: ByteArray
    ): SignalingEnvelope = throw UnsupportedOperationException()

    override fun createPairConfirmEnvelope(
        pbDeviceId: String,
        plaintextJson: String,
        otpConfirmKey: ByteArray
    ): SignalingEnvelope = throw UnsupportedOperationException()

    override fun verifyAndDecryptE2eeEnvelope(
        envelope: SignalingEnvelope,
        senderDevice: PairedDevice,
        encKey: ByteArray
    ): String? = throw UnsupportedOperationException()

    override fun verifyAndDecryptPairRequestEnvelope(
        envelope: SignalingEnvelope,
        otpReqKey: ByteArray
    ): Pair<String, SignalingMessage.PairRequest>? = throw UnsupportedOperationException()

    override fun verifyAndDecryptPairConfirmEnvelope(
        envelope: SignalingEnvelope,
        expectedPaDeviceId: String,
        expectedPaPkHash: String,
        otpConfirmKey: ByteArray
    ): SignalingMessage.PairConfirm? = throw UnsupportedOperationException()

    override fun isViewerAudioPlaybackEnabled(): Boolean = audioPlaybackEnabled
    override fun setViewerAudioPlaybackEnabled(enabled: Boolean) {
        audioPlaybackEnabled = enabled
    }

    private var nightModeSetting = NightModeSetting.AUTO
    override fun getNightModeSetting(): NightModeSetting = nightModeSetting
    override fun setNightModeSetting(setting: NightModeSetting) {
        nightModeSetting = setting
    }
}

class ViewerAudioSettingsTest {

    private lateinit var repository: SecurityRepository

    @Before
    fun setup() {
        repository = TestSecurityRepository()
    }

    @Test
    fun defaultViewerAudioPlayback_isOff() {
        assertFalse("Viewer audio playback must be disabled by default", repository.isViewerAudioPlaybackEnabled())
    }

    @Test
    fun toggleViewerAudioPlayback_persistsState() {
        assertFalse(repository.isViewerAudioPlaybackEnabled())
        repository.setViewerAudioPlaybackEnabled(true)
        assertTrue(repository.isViewerAudioPlaybackEnabled())
        repository.setViewerAudioPlaybackEnabled(false)
        assertFalse(repository.isViewerAudioPlaybackEnabled())
    }

    @Test
    fun defaultNightModeSetting_isAuto() {
        assertEquals(NightModeSetting.AUTO, repository.getNightModeSetting())
    }

    @Test
    fun setNightModeSetting_persistsState() {
        repository.setNightModeSetting(NightModeSetting.NIGHT)
        assertEquals(NightModeSetting.NIGHT, repository.getNightModeSetting())
        repository.setNightModeSetting(NightModeSetting.NORMAL)
        assertEquals(NightModeSetting.NORMAL, repository.getNightModeSetting())
        repository.setNightModeSetting(NightModeSetting.AUTO)
        assertEquals(NightModeSetting.AUTO, repository.getNightModeSetting())
    }
}
