package com.a0soft.gphone.camonitor.security

import com.a0soft.gphone.camonitor.data.model.PairedDevice
import com.a0soft.gphone.camonitor.data.model.SignalingEnvelope
import com.a0soft.gphone.camonitor.data.model.SignalingMessage
import com.a0soft.gphone.camonitor.data.security.ActivePairingContext
import com.a0soft.gphone.camonitor.data.security.CryptoUtils
import com.a0soft.gphone.camonitor.data.security.SecurityRepository
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.security.KeyPair

class MultiCameraTestSecurityRepository : SecurityRepository {
    private val pairedDevices = LinkedHashMap<String, PairedDevice>()
    private val keyPair = CryptoUtils.generateSoftwareEcKeyPair()

    private fun keyOf(deviceId: String, role: String?): String =
        "$deviceId:${if (role == PairedDevice.ROLE_VIEWER) PairedDevice.ROLE_VIEWER else PairedDevice.ROLE_CAMERA}"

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

    override fun getPairedDevices(): List<PairedDevice> = pairedDevices.values.toList()

    override fun addPairedDevice(device: PairedDevice, maxLimit: Int): Boolean {
        val role = device.normalizedRole()
        val key = keyOf(device.deviceId, role)
        val roleCount = pairedDevices.values.count { it.normalizedRole() == role }
        if (roleCount >= maxLimit && !pairedDevices.containsKey(key)) {
            return false
        }
        pairedDevices[key] = device.copy(role = role)
        return true
    }

    override fun removePairedDevice(deviceId: String, role: String?) {
        if (role == null) {
            pairedDevices.entries.removeIf { it.value.deviceId == deviceId }
        } else {
            pairedDevices.remove(keyOf(deviceId, role))
        }
    }

    override fun isDeviceWhitelisted(deviceId: String, role: String?): Boolean =
        getPairedDevice(deviceId, role) != null

    override fun getPairedDevice(deviceId: String, role: String?): PairedDevice? {
        if (role != null) return pairedDevices[keyOf(deviceId, role)]
        return pairedDevices[keyOf(deviceId, PairedDevice.ROLE_CAMERA)]
            ?: pairedDevices[keyOf(deviceId, PairedDevice.ROLE_VIEWER)]
    }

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

    override fun isViewerAudioPlaybackEnabled(): Boolean = false
    override fun setViewerAudioPlaybackEnabled(enabled: Boolean) {}
}

class MultiCameraPairingTest {

    private lateinit var repository: SecurityRepository

    @Before
    fun setup() {
        repository = MultiCameraTestSecurityRepository()
    }

    @Test
    fun constants_verifyLimits() {
        assertEquals(8, SecurityRepository.MAX_PAIRED_CAMERAS)
        assertEquals(8, SecurityRepository.MAX_PAIRED_VIEWERS)
        assertEquals(2, SecurityRepository.MAX_CONCURRENT_VIEWERS)
    }

    @Test
    fun viewer_canPairUpTo8Cameras() {
        for (i in 1..8) {
            val camera = PairedDevice(
                deviceId = "camera-id-$i",
                name = "Camera $i",
                publicKeyBase64 = "pubKey$i",
                pairedTimestamp = System.currentTimeMillis(),
                role = PairedDevice.ROLE_CAMERA
            )
            assertTrue("Camera $i should be paired successfully", repository.addPairedDevice(camera, maxLimit = SecurityRepository.MAX_PAIRED_CAMERAS))
        }
        assertEquals(8, repository.getPairedCameras().size)

        val camera9 = PairedDevice("camera-id-9", "Camera 9", "pubKey9", System.currentTimeMillis(), role = PairedDevice.ROLE_CAMERA)
        assertFalse("9th camera should be rejected when limit is 8", repository.addPairedDevice(camera9, maxLimit = SecurityRepository.MAX_PAIRED_CAMERAS))
    }

    @Test
    fun camera_canPairUpTo8Viewers() {
        for (i in 1..8) {
            val viewer = PairedDevice(
                deviceId = "viewer-id-$i",
                name = "Viewer $i",
                publicKeyBase64 = "pubKey$i",
                pairedTimestamp = System.currentTimeMillis(),
                role = PairedDevice.ROLE_VIEWER
            )
            assertTrue("Viewer $i should be paired successfully", repository.addPairedDevice(viewer, maxLimit = SecurityRepository.MAX_PAIRED_VIEWERS))
        }
        assertEquals(8, repository.getPairedViewers().size)

        val viewer9 = PairedDevice("viewer-id-9", "Viewer 9", "pubKey9", System.currentTimeMillis(), role = PairedDevice.ROLE_VIEWER)
        assertFalse("9th viewer should be rejected when limit is 8", repository.addPairedDevice(viewer9, maxLimit = SecurityRepository.MAX_PAIRED_VIEWERS))
    }

    @Test
    fun mutualRoleIsolation_sameDeviceIdCanCoexistAsCameraAndViewer() {
        val asCamera = PairedDevice("phone-b", "Phone B Cam", "pubKeyB", 1000L, role = PairedDevice.ROLE_CAMERA)
        val asViewer = PairedDevice("phone-b", "Phone B Viewer", "pubKeyB", 2000L, role = PairedDevice.ROLE_VIEWER)

        assertTrue(repository.addPairedDevice(asCamera, SecurityRepository.MAX_PAIRED_CAMERAS))
        assertTrue(repository.addPairedDevice(asViewer, SecurityRepository.MAX_PAIRED_VIEWERS))

        assertEquals(1, repository.getPairedCameras().size)
        assertEquals(1, repository.getPairedViewers().size)
        assertEquals("Phone B Cam", repository.getPairedDevice("phone-b", PairedDevice.ROLE_CAMERA)?.name)
        assertEquals("Phone B Viewer", repository.getPairedDevice("phone-b", PairedDevice.ROLE_VIEWER)?.name)

        // Removing VIEWER role leaves CAMERA role intact
        repository.removePairedDevice("phone-b", PairedDevice.ROLE_VIEWER)
        assertNull(repository.getPairedDevice("phone-b", PairedDevice.ROLE_VIEWER))
        assertNotNull(repository.getPairedDevice("phone-b", PairedDevice.ROLE_CAMERA))
    }

    @Test
    fun testMultiRolePairingCoexistence() {
        for (i in 1..8) {
            assertTrue(
                repository.addPairedDevice(
                    PairedDevice("camera-id-$i", "Camera $i", "pubKeyCam$i", System.currentTimeMillis(), role = PairedDevice.ROLE_CAMERA),
                    maxLimit = SecurityRepository.MAX_PAIRED_CAMERAS
                )
            )
        }
        for (i in 1..8) {
            assertTrue(
                repository.addPairedDevice(
                    PairedDevice("viewer-id-$i", "Viewer $i", "pubKeyView$i", System.currentTimeMillis(), role = PairedDevice.ROLE_VIEWER),
                    maxLimit = SecurityRepository.MAX_PAIRED_VIEWERS
                )
            )
        }

        assertEquals(16, repository.getPairedDevices().size)
        assertEquals(8, repository.getPairedCameras().size)
        assertEquals(8, repository.getPairedViewers().size)
    }
}
