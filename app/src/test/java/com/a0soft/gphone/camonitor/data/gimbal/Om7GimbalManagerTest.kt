package com.a0soft.gphone.camonitor.data.gimbal

import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset
import com.a0soft.gphone.om7ctl.om7.Om7Gimbal
import com.a0soft.gphone.om7ctl.om7.control.ConnectionInfo
import com.a0soft.gphone.om7ctl.om7.control.ConnectionState
import com.a0soft.gphone.om7ctl.om7.control.GimbalPose
import com.a0soft.gphone.om7ctl.om7.control.MountState
import com.a0soft.gphone.om7ctl.om7.control.ScannedDevice
import com.a0soft.gphone.om7ctl.om7.fakes.FakeGimbal
import com.a0soft.gphone.om7ctl.om7.protocol.GimbalCommands
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

private class InMemoryGimbalPreferences : GimbalPreferencesDataSource {
    private var storedEnabled = false
    private var storedAddress: String? = null
    private var storedName: String? = null
    private var storedInvertPan = true
    private var storedInvertTilt = true
    private var storedKeepBtConnected = false
    var storedHomePose: GimbalPose? = null

    override fun isEnabled(): Boolean = storedEnabled
    override fun setEnabled(enabled: Boolean) { storedEnabled = enabled }
    override fun getSavedAddress(): String? = storedAddress
    override fun getSavedName(): String? = storedName
    override fun saveDevice(address: String, name: String) {
        storedAddress = address
        storedName = name
    }
    override fun clearDevice() {
        storedAddress = null
        storedName = null
        storedHomePose = null
    }
    override fun isInvertPan(): Boolean = storedInvertPan
    override fun setInvertPan(invert: Boolean) { storedInvertPan = invert }
    override fun isInvertTilt(): Boolean = storedInvertTilt
    override fun setInvertTilt(invert: Boolean) { storedInvertTilt = invert }
    override fun isKeepBtConnected(): Boolean = storedKeepBtConnected
    override fun setKeepBtConnected(keep: Boolean) { storedKeepBtConnected = keep }
    override fun getHomePose(): GimbalPose? = storedHomePose
    override fun saveHomePose(pose: GimbalPose) { storedHomePose = pose }
    override fun clearHomePose() { storedHomePose = null }
}

@OptIn(ExperimentalCoroutinesApi::class)
class Om7GimbalManagerTest {

    private inline fun withHarness(
        testScope: TestScope,
        prefs: InMemoryGimbalPreferences = InMemoryGimbalPreferences(),
        noinline hasPerm: () -> Boolean = { true },
        block: (Om7GimbalManager, FakeGimbal, InMemoryGimbalPreferences) -> Unit
    ) {
        val fake = FakeGimbal()
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        val managerScope = TestScope(testScope.testScheduler)
        val manager = Om7GimbalManager(
            context = null,
            prefs = prefs,
            gimbalFactory = {
                Om7Gimbal.createForTransport(
                    transport = fake,
                    tickDispatcher = dispatcher,
                    nowMs = { testScope.testScheduler.currentTime }
                )
            },
            permissionChecker = hasPerm,
            scope = managerScope,
            nowMs = { testScope.testScheduler.currentTime }
        )
        try {
            block(manager, fake, prefs)
        } finally {
            manager.close()
        }
    }

    @Test(timeout = 5_000)
    fun testFilterOm7ScanResultsExcludesNonOm7Devices() {
        val devices = listOf(
            ScannedDevice("11:22:33:44:55:01", "Omron BP", -40, hasGimbalService = false, likelyGimbal = true),
            ScannedDevice("11:22:33:44:55:02", "AirPods Pro", -35, hasGimbalService = false, likelyGimbal = false),
            ScannedDevice("AA:BB:CC:11:22:01", "OM7-1234", -55, hasGimbalService = true, likelyGimbal = true),
            ScannedDevice("AA:BB:CC:11:22:02", "OsmoMobile7", -60, hasGimbalService = false, likelyGimbal = true),
            ScannedDevice("AA:BB:CC:11:22:03", "", -70, hasGimbalService = true, likelyGimbal = true)
        )
        val result = Om7GimbalManager.filterOm7ScanResults(devices)
        assertEquals(3, result.size)
        assertTrue(result.none { it.name == "Omron BP" })
        assertTrue(result.none { it.name == "AirPods Pro" })
        assertEquals("OM7-1234", result.first().name)
    }

    @Test(timeout = 5_000)
    fun testSingleControllerLeaseAndBusyFlagPerPeer() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()

            assertTrue(manager.handleMove("viewer-a", 0.5f, 0.0f, "FAST"))
            assertEquals("viewer-a", manager.uiState.value.activeControllerPeerId)
            assertFalse(manager.statusForPeer("viewer-a").busy)
            assertTrue(manager.statusForPeer("viewer-b").busy)

            // Viewer B cannot hijack the lease while Viewer A holds it
            assertFalse(manager.handleMove("viewer-b", -0.5f, 0.0f, "SLOW"))
            assertFalse(manager.handleStop("viewer-b"))
            assertEquals("viewer-a", manager.uiState.value.activeControllerPeerId)

            // Viewer A releases -> lease free for Viewer B
            assertTrue(manager.handleStop("viewer-a"))
            assertNull(manager.uiState.value.activeControllerPeerId)
            assertFalse(manager.statusForPeer("viewer-b").busy)
            assertTrue(manager.handleMove("viewer-b", -0.3f, 0.2f, "SLOW"))
            assertEquals("viewer-b", manager.uiState.value.activeControllerPeerId)
        }
    }

    @Test(timeout = 5_000)
    fun testDeadmanTimeoutReleasesLeaseAndStopsMotion() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()

            assertTrue(manager.handleMove("viewer-a", 0.6f, 0.0f, "MEDIUM"))
            assertEquals("viewer-a", manager.uiState.value.activeControllerPeerId)

            // Keepalive within 450 ms prevents deadman trigger
            advanceTimeBy(200L)
            runCurrent()
            assertTrue(manager.handleMove("viewer-a", 0.6f, 0.0f, "MEDIUM"))
            advanceTimeBy(300L)
            runCurrent()
            assertEquals("viewer-a", manager.uiState.value.activeControllerPeerId)

            // Silence > 450 ms triggers deadman release
            advanceTimeBy(200L)
            runCurrent()
            assertNull(manager.uiState.value.activeControllerPeerId)
        }
    }

    @Test(timeout = 5_000)
    fun testPeerDisconnectReleasesLeaseImmediately() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()

            assertTrue(manager.handleMove("viewer-a", 0.4f, -0.4f, null))
            assertEquals("viewer-a", manager.uiState.value.activeControllerPeerId)

            manager.onPeerDisconnected("viewer-a")
            assertNull(manager.uiState.value.activeControllerPeerId)
        }
    }

    @Test(timeout = 5_000)
    fun testSetHomeAndGoHomeAvoidOrientationFlipAndValidateMissingHome() = runTest {
        withHarness(this) { manager, fake, prefs ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()

            // No Home saved yet -> Go Home sets NO_HOME error
            assertFalse(manager.handleGoHome("viewer-a"))
            assertEquals(ControlCommand.GimbalStatus.ERROR_NO_HOME, manager.statusForPeer("viewer-a").error)

            // Emit valid attitude -> Set Home succeeds and persists
            fake.emitAttitudeQuat(yawDeg = 18f, pitchDeg = -6f, rollDeg = -180f, panMotorDeg = 18f)
            runCurrent()
            assertTrue(manager.handleSetHome("viewer-a"))
            assertTrue(manager.statusForPeer("viewer-a").hasHome)
            assertNotNull(prefs.storedHomePose)
            assertEquals(18f, prefs.storedHomePose!!.panMotorDeg, 0.5f)

            // Even if mount orientation changed later, Go Home must NEVER emit 04/3A orientation command
            fake.sentParsedFrames.clear()
            assertTrue(manager.handleGoHome("viewer-a"))
            advanceTimeBy(120L)
            runCurrent()
            val orientationFrames = fake.sentParsedFrames.filter {
                it.cmdSet == GimbalCommands.CMD_SET_GIMBAL && it.cmdId == GimbalCommands.CMD_ORIENTATION
            }
            assertTrue("Go Home must never emit 04/3A orientation flip", orientationFrames.isEmpty())
        }
    }

    @Test(timeout = 5_000)
    fun testSharedAppConflictErrorAndMacRedaction() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnection(
                ConnectionInfo(state = ConnectionState.CONNECTED, address = "AA:BB:CC:11:22:33", sharedWithOtherApp = true)
            )
            runCurrent()
            assertEquals(ControlCommand.GimbalStatus.ERROR_SHARED_APP, manager.statusForPeer("viewer-a").error)
            assertEquals("AA:BB:**:**:22:33", Om7GimbalManager.redactMacForLog("AA:BB:CC:11:22:33"))
            assertEquals("none", Om7GimbalManager.redactMacForLog(null))
        }
    }

    @Test(timeout = 5_000)
    fun testAvailableIsFalseWhenDisabledOrUnpaired() = runTest {
        withHarness(this) { manager, _, _ ->
            val status = manager.statusForPeer("viewer-a")
            assertFalse(status.available)
            assertEquals(ControlCommand.GimbalStatus.STATE_UNAVAILABLE, status.state)
        }
    }

    @Test(timeout = 5_000)
    fun testLevelRollForMount() {
        assertEquals(-90f, Om7GimbalManager.levelRollForMount(MountState.PORTRAIT), 0.01f)
        assertEquals(-180f, Om7GimbalManager.levelRollForMount(MountState.LANDSCAPE), 0.01f)
        assertEquals(-180f, Om7GimbalManager.levelRollForMount(MountState.UNKNOWN), 0.01f)
    }

    @Test(timeout = 5_000)
    fun testInvertPanAndTiltDefaultToTrue() = runTest {
        withHarness(this) { manager, _, _ ->
            assertTrue(manager.uiState.value.invertPan)
            assertTrue(manager.uiState.value.invertTilt)
        }
    }

    @Test(timeout = 5_000)
    fun testAttitudeUpdatesDecoupledFromUiState() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()

            val stateBefore = manager.uiState.value
            fake.emitAttitudeQuat(yawDeg = 22.5f, pitchDeg = -8.0f, rollDeg = -180f, panMotorDeg = 22.5f)
            runCurrent()

            // Attitude updates must flow through manager.attitude without mutating uiState
            assertEquals(stateBefore, manager.uiState.value)
            assertNotNull(manager.attitude.value)
            assertEquals(22.5f, manager.statusForPeer("viewer-a").pan ?: 0f, 0.5f)
            assertEquals(-8.0f, manager.statusForPeer("viewer-a").pitch ?: 0f, 0.5f)
        }
    }

    @Test(timeout = 5_000)
    fun testBurstGuard30HzAndSpeedOverrideRestoresDefault() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()

            // First move accepted with FAST override; second move 10ms later dropped by 33ms guard
            assertTrue(manager.handleMove("viewer-a", 0.5f, 0.0f, "FAST"))
            advanceTimeBy(10L)
            assertFalse(manager.handleMove("viewer-a", 0.6f, 0.0f, "FAST"))

            // Move 30ms later (total 40ms >= 33ms) accepted
            advanceTimeBy(30L)
            assertTrue(manager.handleMove("viewer-a", 0.7f, 0.0f, "FAST"))

            // Releasing restores default MEDIUM speed (reported in statusForPeer)
            assertTrue(manager.handleStop("viewer-a"))
            assertEquals(GimbalSpeedPreset.MEDIUM.name, manager.statusForPeer("viewer-a").speed)
        }
    }

    @Test(timeout = 5_000)
    fun testSetHomeRecenterCancelLeaseAndBluetoothOffHandling() = runTest {
        withHarness(this) { manager, fake, _ ->
            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            fake.emitAttitudeQuat(yawDeg = 10f, pitchDeg = -3f, rollDeg = -180f, panMotorDeg = 10f)
            runCurrent()

            // Viewer A holds active lease -> Viewer B cannot overwrite Home, recenter, or cancel
            assertTrue(manager.handleMove("viewer-a", 0.4f, 0.0f, null))
            assertFalse(manager.handleSetHome("viewer-b"))
            assertFalse(manager.handleRecenter("viewer-b"))
            assertFalse(manager.handleCancel("viewer-b"))

            // Viewer A can recenter & cancel
            assertTrue(manager.handleRecenter("viewer-a"))
            assertTrue(manager.handleCancel("viewer-a"))

            // Bluetooth turning off clears lease and sets ERROR_BT_OFF
            assertTrue(manager.handleMove("viewer-a", 0.4f, 0.0f, null))
            manager.onBluetoothStateChanged(false)
            assertNull(manager.uiState.value.activeControllerPeerId)
            assertEquals(ControlCommand.GimbalStatus.ERROR_BT_OFF, manager.statusForPeer("viewer-a").error)

            // Raw MACs embedded in om7lib log text are redacted
            assertEquals(
                "Connecting GATT AA:BB:**:**:EE:FF (retry)",
                Om7GimbalManager.redactMacsInText("Connecting GATT AA:BB:CC:DD:EE:FF (retry)")
            )
        }
    }

    @Test(timeout = 5_000)
    fun testKeepBtConnectedDefaultsToFalseAndControlsPreviewPauseDisconnect() = runTest {
        withHarness(this) { manager, fake, prefs ->
            assertFalse(manager.uiState.value.keepBtConnected)
            assertFalse(prefs.isKeepBtConnected())

            manager.pairAndConnect("AA:BB:CC:11:22:33", "OM7-TEST")
            fake.setConnected()
            runCurrent()
            assertTrue(manager.uiState.value.isConnected)

            // Default (keepBtConnected = false): preview pause disconnects BLE
            manager.onCameraPreviewPaused()
            runCurrent()
            assertFalse(manager.uiState.value.isConnected)

            // Calling connectSavedIfEnabled() reconnects when preview resumes
            assertTrue(manager.connectSavedIfEnabled())
            fake.setConnected()
            runCurrent()
            assertTrue(manager.uiState.value.isConnected)

            // Repeated connectSavedIfEnabled() while connected/setting up is a no-op (e.g. rotation)
            val prevState = manager.uiState.value.connectionInfo.state
            assertTrue(manager.connectSavedIfEnabled())
            assertEquals(prevState, manager.uiState.value.connectionInfo.state)

            // When keepBtConnected = true: preview pause keeps BLE connected
            manager.setKeepBtConnected(true)
            assertTrue(prefs.isKeepBtConnected())
            assertTrue(manager.uiState.value.keepBtConnected)
            manager.onCameraPreviewPaused()
            runCurrent()
            assertTrue(manager.uiState.value.isConnected)
        }
    }
}
