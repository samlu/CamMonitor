package com.a0soft.gphone.camonitor.data.gimbal

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.data.model.GimbalSpeedPreset
import com.a0soft.gphone.camonitor.log.AppLogger
import com.a0soft.gphone.om7ctl.om7.Om7Gimbal
import com.a0soft.gphone.om7ctl.om7.Om7Logger
import com.a0soft.gphone.om7ctl.om7.control.Attitude
import com.a0soft.gphone.om7ctl.om7.control.BatteryState
import com.a0soft.gphone.om7ctl.om7.control.ConnectionInfo
import com.a0soft.gphone.om7ctl.om7.control.ConnectionState
import com.a0soft.gphone.om7ctl.om7.control.GimbalPose
import com.a0soft.gphone.om7ctl.om7.control.MountState
import com.a0soft.gphone.om7ctl.om7.control.OperationState
import com.a0soft.gphone.om7ctl.om7.control.ScannedDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GimbalManagerState(
    val enabled: Boolean = false,
    val savedAddress: String? = null,
    val savedName: String? = null,
    val defaultSpeed: GimbalSpeedPreset = GimbalSpeedPreset.MEDIUM,
    val invertPan: Boolean = true,
    val invertTilt: Boolean = true,
    val keepBtConnected: Boolean = false,
    val homePose: GimbalPose? = null,
    val connectionInfo: ConnectionInfo = ConnectionInfo(),
    val scannedOm7Devices: List<ScannedDevice> = emptyList(),
    val mountState: MountState = MountState.UNKNOWN,
    val battery: BatteryState? = null,
    val asleep: Boolean = false,
    val handleActive: Boolean = false,
    val autoOp: String = ControlCommand.GimbalStatus.AUTO_OP_NONE,
    val activeControllerPeerId: String? = null,
    val errorCode: String? = null,
    val hasBlePermission: Boolean = true
) {
    val isAvailable: Boolean get() = enabled && !savedAddress.isNullOrBlank()
    val isConnected: Boolean get() = connectionInfo.isConnected
}

/**
 * Application-scoped manager bridging CamMonitor's DataChannel/service lifecycle with
 * `io.github.samlu:om7lib:1.0.1` (`Om7Gimbal`).
 *
 * Strictly exposes Pan, Tilt, 600 ms Re-center, and Set/Go Home (never Roll or 04/3A orientation).
 */
class Om7GimbalManager(
    private val context: Context?,
    private val prefs: GimbalPreferencesDataSource,
    private val gimbalFactory: () -> Om7Gimbal = {
        requireNotNull(context) { "Context required for default Om7Gimbal factory" }
        Om7Gimbal.create(context.applicationContext, logger = CamMonitorOm7Logger())
    },
    private val permissionChecker: () -> Boolean = {
        context?.let { Om7Gimbal.hasRequiredPermissions(it) } ?: true
    },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val deadmanTimeoutMs: Long = DEFAULT_DEADMAN_TIMEOUT_MS,
    private val minMoveIntervalMs: Long = DEFAULT_MIN_MOVE_INTERVAL_MS,
    private val attitudeBroadcastIntervalMs: Long = DEFAULT_ATTITUDE_BROADCAST_INTERVAL_MS
) {
    private val tag = "Om7GimbalManager"

    @Volatile
    private var gimbalInstance: Om7Gimbal? = null
    private var observersJob: Job? = null
    private var deadmanJob: Job? = null
    private var btReceiverRegistered = false
    private var lastAttitudeEmitMs: Long? = null
    private var lastMoveAcceptedMs = HashMap<String, Long>()
    private var lastAppliedSpeedPreset: GimbalSpeedPreset? = null
    private var transientErrorCode: String? = null
    private var lastObservedOpState: OperationState = OperationState.Idle

    private val lock = Any()

    private val _uiState = MutableStateFlow(
        GimbalManagerState(
            enabled = prefs.isEnabled(),
            savedAddress = prefs.getSavedAddress(),
            savedName = prefs.getSavedName(),
            invertPan = prefs.isInvertPan(),
            invertTilt = prefs.isInvertTilt(),
            keepBtConnected = prefs.isKeepBtConnected(),
            homePose = prefs.getHomePose(),
            hasBlePermission = permissionChecker()
        )
    )
    val uiState: StateFlow<GimbalManagerState> = _uiState.asStateFlow()

    /**
     * High-frequency (10–25 Hz) live gimbal attitude kept separate from [uiState] so screens that
     * do not render live angles (CameraModeScreen, SettingsScreen) never recompose at 20 Hz.
     */
    private val _attitude = MutableStateFlow<Attitude?>(null)
    val attitude: StateFlow<Attitude?> = _attitude.asStateFlow()

    private val _statusBroadcastSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    val statusBroadcastSignal: SharedFlow<Unit> = _statusBroadcastSignal.asSharedFlow()

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    onBluetoothStateChanged(enabled = false)
                }
                BluetoothAdapter.STATE_ON -> {
                    onBluetoothStateChanged(enabled = true)
                }
            }
        }
    }

    private fun ensureGimbalLocked(): Om7Gimbal {
        gimbalInstance?.let { return it }
        val created = gimbalFactory()
        created.setMaxSpeedDps(_uiState.value.defaultSpeed.dps)
        created.setAxisInvert(
            yaw = _uiState.value.invertPan,
            pitch = _uiState.value.invertTilt,
            roll = false
        )
        created.setAutoReconnect(true)
        gimbalInstance = created
        startObservingLocked(created)
        registerBtReceiverIfNeeded()
        return created
    }

    private fun registerBtReceiverIfNeeded() {
        val ctx = context?.applicationContext ?: return
        if (btReceiverRegistered) return
        try {
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.registerReceiver(ctx, btStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(btStateReceiver, filter)
            }
            btReceiverRegistered = true
        } catch (e: Exception) {
            AppLogger.w(tag, "Failed to register Bluetooth state receiver: ${e.message}")
        }
    }

    private fun unregisterBtReceiverLocked() {
        val ctx = context?.applicationContext ?: return
        if (!btReceiverRegistered) return
        try {
            ctx.unregisterReceiver(btStateReceiver)
        } catch (_: Exception) {
            // Receiver may already be unregistered during teardown.
        }
        btReceiverRegistered = false
    }

    private fun startObservingLocked(om7: Om7Gimbal) {
        observersJob?.cancel()
        observersJob = scope.launch {
            launch {
                om7.connectionInfo.collect { info ->
                    val err = synchronized(lock) {
                        deriveErrorCode(info, _uiState.value.hasBlePermission, transientErrorCode)
                    }
                    _uiState.update { it.copy(connectionInfo = info, errorCode = err) }
                    if (!info.isConnected) {
                        _attitude.value = null
                        clearLeaseAndStopDeadman(releaseSpeed = false)
                    }
                    emitStatusSignal()
                }
            }
            launch {
                om7.scannedDevices.collect { devices ->
                    val filtered = filterOm7ScanResults(devices)
                    _uiState.update { it.copy(scannedOm7Devices = filtered) }
                }
            }
            launch {
                om7.attitude.collect { att ->
                    _attitude.value = att
                    val shouldEmit = synchronized(lock) {
                        val now = nowMs()
                        val last = lastAttitudeEmitMs
                        if (last == null || now - last >= attitudeBroadcastIntervalMs) {
                            lastAttitudeEmitMs = now
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldEmit) {
                        emitStatusSignal()
                    }
                }
            }
            launch {
                om7.mountState.collect { mount ->
                    _uiState.update { it.copy(mountState = mount) }
                }
            }
            launch {
                om7.battery.collect { bat ->
                    val prevPct = _uiState.value.battery?.percent
                    _uiState.update { it.copy(battery = bat) }
                    if (bat?.percent != prevPct) {
                        emitStatusSignal()
                    }
                }
            }
            launch {
                om7.isGimbalAsleep.collect { asleep ->
                    if (_uiState.value.asleep != asleep) {
                        _uiState.update { it.copy(asleep = asleep) }
                        if (asleep) {
                            clearLeaseAndStopDeadman(releaseSpeed = true)
                        }
                        emitStatusSignal()
                    }
                }
            }
            launch {
                om7.isPhysicalStickActive.collect { active ->
                    if (_uiState.value.handleActive != active) {
                        _uiState.update { it.copy(handleActive = active) }
                        emitStatusSignal()
                    }
                }
            }
            launch {
                om7.operationState.collect { op ->
                    val mapped = mapAutoOp(op)
                    val (err, shouldEmit) = synchronized(lock) {
                        when (op) {
                            is OperationState.RecenterFailed -> {
                                transientErrorCode = ControlCommand.GimbalStatus.ERROR_RECENTER_FAILED
                            }
                            is OperationState.MoveToPoseFailed -> {
                                transientErrorCode = ControlCommand.GimbalStatus.ERROR_GO_HOME_FAILED
                            }
                            is OperationState.Centered, is OperationState.AtTargetPose -> {
                                transientErrorCode = null
                            }
                            else -> Unit
                        }
                        val prevMapped = _uiState.value.autoOp
                        val nextErr = deriveErrorCode(_uiState.value.connectionInfo, _uiState.value.hasBlePermission, transientErrorCode)
                        val emit = mapped != prevMapped ||
                            op.javaClass != lastObservedOpState.javaClass ||
                            nextErr != _uiState.value.errorCode
                        lastObservedOpState = op
                        nextErr to emit
                    }
                    _uiState.update { it.copy(autoOp = mapped, errorCode = err) }
                    if (shouldEmit) {
                        emitStatusSignal()
                    }
                }
            }
        }
    }

    private fun emitStatusSignal() {
        _statusBroadcastSignal.tryEmit(Unit)
    }

    // ------------------------------------------------------------------ Permissions & Settings

    fun refreshPermissionState(): Boolean {
        val granted = permissionChecker()
        val prev = _uiState.value.hasBlePermission
        if (prev != granted) {
            val err = synchronized(lock) {
                deriveErrorCode(_uiState.value.connectionInfo, granted, transientErrorCode)
            }
            _uiState.update { it.copy(hasBlePermission = granted, errorCode = err) }
            if (!granted) {
                onPermissionsRevoked()
            } else {
                emitStatusSignal()
            }
        }
        return granted
    }

    fun setEnabled(enabled: Boolean) {
        prefs.setEnabled(enabled)
        synchronized(lock) { transientErrorCode = null }
        val granted = refreshPermissionState()
        _uiState.update {
            it.copy(
                enabled = enabled,
                errorCode = if (enabled) deriveErrorCode(it.connectionInfo, granted, null) else null
            )
        }
        if (!enabled) {
            disconnectAsync(forget = false)
        }
        emitStatusSignal()
    }

    fun setAxisInvert(invertPan: Boolean, invertTilt: Boolean) {
        prefs.setInvertPan(invertPan)
        prefs.setInvertTilt(invertTilt)
        _uiState.update { it.copy(invertPan = invertPan, invertTilt = invertTilt) }
        synchronized(lock) {
            gimbalInstance?.setAxisInvert(yaw = invertPan, pitch = invertTilt, roll = false)
        }
    }

    fun setKeepBtConnected(keep: Boolean) {
        prefs.setKeepBtConnected(keep)
        _uiState.update { it.copy(keepBtConnected = keep) }
    }

    fun startScan(): Boolean {
        if (!refreshPermissionState()) {
            _uiState.update { it.copy(errorCode = ControlCommand.GimbalStatus.ERROR_PERMISSION) }
            emitStatusSignal()
            return false
        }
        val om7 = synchronized(lock) {
            transientErrorCode = null
            ensureGimbalLocked()
        }
        _uiState.update { it.copy(scannedOm7Devices = emptyList()) }
        AppLogger.i(tag, "Starting OM7 BLE scan (filtered to OM7/Osmo devices only)")
        om7.startScan()
        return true
    }

    fun stopScan() {
        synchronized(lock) {
            gimbalInstance?.stopScan()
        }
    }

    fun pairAndConnect(address: String, name: String): Boolean {
        val cleanAddress = address.trim()
        val cleanName = name.trim().ifEmpty { "OM7" }
        if (cleanAddress.isEmpty()) return false
        if (!refreshPermissionState()) {
            _uiState.update { it.copy(errorCode = ControlCommand.GimbalStatus.ERROR_PERMISSION) }
            emitStatusSignal()
            return false
        }
        prefs.setEnabled(true)
        prefs.saveDevice(cleanAddress, cleanName)
        _uiState.update {
            it.copy(
                enabled = true,
                savedAddress = cleanAddress,
                savedName = cleanName,
                homePose = prefs.getHomePose()
            )
        }
        val om7 = synchronized(lock) {
            transientErrorCode = null
            ensureGimbalLocked()
        }
        om7.stopScan()
        om7.setAutoReconnect(true)
        AppLogger.i(tag, "Connecting to OM7 '$cleanName' (${redactMacForLog(cleanAddress)})")
        om7.connect(cleanAddress, name = cleanName)
        emitStatusSignal()
        return true
    }

    fun connectSavedIfEnabled(): Boolean {
        val state = _uiState.value
        val address = state.savedAddress ?: return false
        if (!state.enabled) return false
        if (!refreshPermissionState()) {
            _uiState.update { it.copy(errorCode = ControlCommand.GimbalStatus.ERROR_PERMISSION) }
            emitStatusSignal()
            return false
        }
        val om7 = synchronized(lock) {
            transientErrorCode = null
            ensureGimbalLocked()
        }
        val curState = om7.connectionInfo.value.state
        if (om7.connectionInfo.value.isConnected ||
            curState == ConnectionState.CONNECTING ||
            curState == ConnectionState.SETTING_UP
        ) {
            return true
        }
        om7.setAutoReconnect(true)
        AppLogger.i(tag, "Auto-connecting saved OM7 '${state.savedName ?: "OM7"}' (${redactMacForLog(address)})")
        om7.connect(address, name = state.savedName)
        emitStatusSignal()
        return true
    }

    fun disconnectAsync(forget: Boolean = false) {
        clearLeaseAndStopDeadman(releaseSpeed = true)
        synchronized(lock) {
            gimbalInstance?.stopScan()
            gimbalInstance?.setAutoReconnect(false)
            gimbalInstance?.disconnect(forget = forget)
            if (forget) {
                transientErrorCode = null
            }
        }
        _attitude.value = null
        if (forget) {
            prefs.clearDevice()
            _uiState.update {
                it.copy(
                    savedAddress = null,
                    savedName = null,
                    homePose = null,
                    scannedOm7Devices = emptyList(),
                    errorCode = null
                )
            }
        }
        emitStatusSignal()
    }

    fun disconnectIfNotStreaming(isServiceRunning: Boolean) {
        stopScan()
        if (!isServiceRunning) {
            disconnectAsync(forget = false)
        }
    }

    /**
     * Called when CameraMonitorService pauses camera capture/preview (e.g. `PAUSED_INACTIVITY`).
     * Disconnects BLE unless the user enabled "Keep Bluetooth connected".
     */
    fun onCameraPreviewPaused() {
        if (_uiState.value.keepBtConnected) {
            AppLogger.d(tag, "Camera preview paused; keeping OM7 BLE connected (keepBtConnected=true)")
            return
        }
        AppLogger.i(tag, "Camera preview paused; disconnecting OM7 BLE (keepBtConnected=false)")
        disconnectAsync(forget = false)
    }

    fun disconnectForServiceStop() {
        clearLeaseAndStopDeadman(releaseSpeed = true)
        val om7 = synchronized(lock) { gimbalInstance }
        if (om7 != null) {
            om7.stopScan()
            om7.setAutoReconnect(false)
            val curState = om7.connectionInfo.value.state
            if (curState != ConnectionState.IDLE && curState != ConnectionState.DISCONNECTED) {
                AppLogger.i(tag, "Service stopping: halting motion and disconnecting OM7 BLE on IO")
                try {
                    om7.emergencyStop()
                } catch (e: Exception) {
                    AppLogger.w(tag, "OM7 emergencyStop failed during shutdown: ${e.message}")
                }
                scope.launch(Dispatchers.IO) {
                    try {
                        om7.disconnectSync(forget = false, timeoutMs = 500L)
                    } catch (e: Exception) {
                        AppLogger.w(tag, "OM7 disconnectSync failed during shutdown: ${e.message}")
                    }
                }
            }
        }
        _attitude.value = null
        emitStatusSignal()
    }

    fun forgetDevice() {
        AppLogger.i(tag, "Forgetting saved OM7 gimbal device")
        disconnectAsync(forget = true)
    }

    fun onBluetoothStateChanged(enabled: Boolean) {
        val om7 = synchronized(lock) { gimbalInstance } ?: return
        if (!enabled) {
            clearLeaseAndStopDeadman(releaseSpeed = true)
        }
        val err = synchronized(lock) {
            transientErrorCode = if (!enabled) ControlCommand.GimbalStatus.ERROR_BT_OFF else null
            deriveErrorCode(_uiState.value.connectionInfo, _uiState.value.hasBlePermission, transientErrorCode)
        }
        om7.onBluetoothStateChanged(enabled)
        _uiState.update { it.copy(errorCode = err) }
        emitStatusSignal()
    }

    fun onPermissionsRevoked() {
        clearLeaseAndStopDeadman(releaseSpeed = true)
        synchronized(lock) {
            gimbalInstance?.onPermissionsRevoked()
        }
        _uiState.update {
            it.copy(hasBlePermission = false, errorCode = ControlCommand.GimbalStatus.ERROR_PERMISSION)
        }
        emitStatusSignal()
    }

    fun clearHomePose() {
        prefs.clearHomePose()
        _uiState.update { it.copy(homePose = null) }
        emitStatusSignal()
    }

    // ------------------------------------------------------------------ Local / Remote Control

    /**
     * Handles remote Viewer `GIMBAL_MOVE` (or local Settings test pad via `peerId = LOCAL_PEER_ID`).
     * Enforces single-controller lease, 30 Hz rate guard, `450 ms` deadman timer, and zero Roll.
     */
    fun handleMove(peerId: String, yaw: Float, pitch: Float, speedOverride: String? = null): Boolean {
        if (!yaw.isFinite() || !pitch.isFinite()) return false
        val cleanYaw = yaw.coerceIn(-1f, 1f)
        val cleanPitch = pitch.coerceIn(-1f, 1f)
        if (cleanYaw == 0f && cleanPitch == 0f) {
            return handleStop(peerId)
        }

        val leaseChanged: Boolean
        synchronized(lock) {
            val state = _uiState.value
            if (!state.enabled || !state.isConnected || state.asleep) return false
            val om7 = gimbalInstance ?: return false
            val currentOwner = state.activeControllerPeerId
            if (currentOwner != null && currentOwner != peerId) {
                return false
            }
            val now = nowMs()
            val lastMs = lastMoveAcceptedMs[peerId]
            if (currentOwner == peerId && lastMs != null && now - lastMs < minMoveIntervalMs) {
                // Still reset deadman so legitimate high-rate drags stay alive.
                restartDeadmanLocked(peerId)
                return false
            }
            lastMoveAcceptedMs[peerId] = now
            leaseChanged = currentOwner != peerId
            if (leaseChanged) {
                _uiState.update { it.copy(activeControllerPeerId = peerId) }
            }
            val targetPreset = GimbalSpeedPreset.fromWire(speedOverride) ?: state.defaultSpeed
            if (lastAppliedSpeedPreset != targetPreset) {
                om7.setMaxSpeedDps(targetPreset.dps)
                lastAppliedSpeedPreset = targetPreset
            }
            transientErrorCode = null
            restartDeadmanLocked(peerId)
            // Execute inside lock so a concurrent handleStop / deadman / disconnect cannot be
            // overwritten by a late setJoystickYawPitch() leaving om7lib's 25 Hz loop active.
            om7.setJoystickYawPitch(yawNorm = cleanYaw, pitchNorm = cleanPitch)
        }

        if (leaseChanged) {
            AppLogger.d(tag, "Gimbal lease acquired by $peerId")
            emitStatusSignal()
        }
        return true
    }

    fun handleStop(peerId: String): Boolean {
        val released: Boolean
        synchronized(lock) {
            val owner = _uiState.value.activeControllerPeerId
            if (owner != null && owner != peerId) return false
            deadmanJob?.cancel()
            deadmanJob = null
            lastMoveAcceptedMs.remove(peerId)
            released = owner != null
            _uiState.update { it.copy(activeControllerPeerId = null) }
            restoreDefaultSpeedLocked()
            gimbalInstance?.releaseJoystickYawPitch()
        }
        if (released) {
            AppLogger.d(tag, "Gimbal lease released by $peerId")
            emitStatusSignal()
        }
        return true
    }

    fun handleRecenter(peerId: String): Boolean {
        val accepted = synchronized(lock) {
            val state = _uiState.value
            if (!state.enabled || !state.isConnected || state.asleep || state.handleActive) return false
            val owner = state.activeControllerPeerId
            if (owner != null && owner != peerId) return false
            val om7 = gimbalInstance ?: return false
            deadmanJob?.cancel()
            deadmanJob = null
            _uiState.update { it.copy(activeControllerPeerId = null) }
            restoreDefaultSpeedLocked()
            transientErrorCode = null
            om7.releaseJoystickYawPitch()
            om7.recenter()
            true
        }
        if (!accepted) return false
        AppLogger.i(tag, "Gimbal re-center requested by $peerId")
        emitStatusSignal()
        return true
    }

    fun handleSetHome(peerId: String): Boolean {
        val pose: GimbalPose?
        synchronized(lock) {
            val state = _uiState.value
            if (!state.enabled || !state.isConnected || state.asleep) return false
            val owner = state.activeControllerPeerId
            if (owner != null && owner != peerId) return false
            val om7 = gimbalInstance ?: return false
            pose = om7.capturePose()
            if (pose == null) {
                transientErrorCode = ControlCommand.GimbalStatus.ERROR_SET_HOME_FAILED
                _uiState.update { it.copy(errorCode = transientErrorCode) }
            } else {
                transientErrorCode = null
            }
        }
        if (pose == null) {
            emitStatusSignal()
            return false
        }
        prefs.saveHomePose(pose)
        _uiState.update { it.copy(homePose = pose, errorCode = null) }
        AppLogger.i(
            tag,
            "Gimbal Home saved by $peerId (pan=${"%.1f".format(pose.panMotorDeg)}°, pitch=${"%.1f".format(pose.pitchDeg)}°)"
        )
        emitStatusSignal()
        return true
    }

    /**
     * Moves to the saved Home pose **without** flipping Portrait/Landscape orientation (`04/3A`),
     * by substituting the current mount state and corresponding level roll angle.
     */
    fun handleGoHome(peerId: String): Boolean {
        var missingHome = false
        val mountSafePose: GimbalPose = synchronized(lock) {
            val state = _uiState.value
            if (!state.enabled || !state.isConnected || state.asleep || state.handleActive) return false
            val owner = state.activeControllerPeerId
            if (owner != null && owner != peerId) return false
            val savedHome = state.homePose
            if (savedHome == null) {
                missingHome = true
                transientErrorCode = ControlCommand.GimbalStatus.ERROR_NO_HOME
                _uiState.update { it.copy(errorCode = transientErrorCode) }
                return@synchronized null
            }
            val om7 = gimbalInstance ?: return false
            deadmanJob?.cancel()
            deadmanJob = null
            _uiState.update { it.copy(activeControllerPeerId = null) }
            restoreDefaultSpeedLocked()
            transientErrorCode = null
            val currentMount = om7.mountState.value.takeIf { it != MountState.UNKNOWN }
                ?: savedHome.mountState
            val safe = savedHome.copy(
                mountState = currentMount,
                rollDeg = levelRollForMount(currentMount)
            )
            om7.releaseJoystickYawPitch()
            om7.moveToPose(safe)
            safe
        } ?: run {
            if (missingHome) emitStatusSignal()
            return false
        }
        AppLogger.i(
            tag,
            "Gimbal Go Home requested by $peerId (pan=${"%.1f".format(mountSafePose.panMotorDeg)}°, pitch=${"%.1f".format(mountSafePose.pitchDeg)}°, mount=${mountSafePose.mountState})"
        )
        emitStatusSignal()
        return true
    }

    fun handleCancel(peerId: String): Boolean {
        val accepted = synchronized(lock) {
            val owner = _uiState.value.activeControllerPeerId
            if (owner != null && owner != peerId) return false
            val om7 = gimbalInstance ?: return false
            om7.cancelOperation()
            true
        }
        if (!accepted) return false
        emitStatusSignal()
        return true
    }

    fun onPeerDisconnected(peerId: String) {
        val released = synchronized(lock) {
            lastMoveAcceptedMs.remove(peerId)
            if (_uiState.value.activeControllerPeerId != peerId) return@synchronized false
            deadmanJob?.cancel()
            deadmanJob = null
            _uiState.update { it.copy(activeControllerPeerId = null) }
            restoreDefaultSpeedLocked()
            gimbalInstance?.releaseJoystickYawPitch()
            true
        }
        if (released) {
            AppLogger.i(tag, "Gimbal lease auto-released on peer disconnect: $peerId")
            emitStatusSignal()
        }
    }

    private fun restartDeadmanLocked(peerId: String) {
        deadmanJob?.cancel()
        deadmanJob = scope.launch {
            delay(deadmanTimeoutMs)
            val timedOut = synchronized(lock) {
                if (_uiState.value.activeControllerPeerId != peerId) return@synchronized false
                _uiState.update { it.copy(activeControllerPeerId = null) }
                restoreDefaultSpeedLocked()
                gimbalInstance?.releaseJoystickYawPitch()
                true
            }
            if (timedOut) {
                AppLogger.w(tag, "Gimbal deadman timeout (${deadmanTimeoutMs}ms) — stopped motion for $peerId")
                emitStatusSignal()
            }
        }
    }

    private fun clearLeaseAndStopDeadman(releaseSpeed: Boolean) {
        val hadOwner = synchronized(lock) {
            deadmanJob?.cancel()
            deadmanJob = null
            lastMoveAcceptedMs.clear()
            val owner = _uiState.value.activeControllerPeerId
            _uiState.update { it.copy(activeControllerPeerId = null) }
            restoreDefaultSpeedLocked()
            if (releaseSpeed) {
                gimbalInstance?.releaseJoystickYawPitch()
            }
            owner != null
        }
        if (hadOwner) {
            emitStatusSignal()
        }
    }

    private fun restoreDefaultSpeedLocked() {
        val defaultPreset = _uiState.value.defaultSpeed
        if (lastAppliedSpeedPreset != defaultPreset) {
            gimbalInstance?.setMaxSpeedDps(defaultPreset.dps)
            lastAppliedSpeedPreset = defaultPreset
        }
    }

    // ------------------------------------------------------------------ Status Projection

    fun statusForPeer(peerId: String?): ControlCommand.GimbalStatus {
        val s = _uiState.value
        val available = s.isAvailable
        if (!available) {
            return ControlCommand.GimbalStatus(
                available = false,
                state = ControlCommand.GimbalStatus.STATE_UNAVAILABLE,
                speed = s.defaultSpeed.name
            )
        }
        val linkState = when (s.connectionInfo.state) {
            ConnectionState.CONNECTED -> ControlCommand.GimbalStatus.STATE_CONNECTED
            ConnectionState.CONNECTING, ConnectionState.SETTING_UP, ConnectionState.SCANNING ->
                ControlCommand.GimbalStatus.STATE_CONNECTING
            ConnectionState.ERROR -> ControlCommand.GimbalStatus.STATE_ERROR
            ConnectionState.IDLE, ConnectionState.DISCONNECTED ->
                if (s.errorCode != null) ControlCommand.GimbalStatus.STATE_ERROR
                else ControlCommand.GimbalStatus.STATE_DISCONNECTED
        }
        val att = _attitude.value
        val pan = (att?.panMotorDeg ?: att?.yawDeg)?.takeIf { it.isFinite() }?.coerceIn(-180f, 180f)
        val pitch = att?.pitchDeg?.takeIf { it.isFinite() }?.coerceIn(-180f, 180f)
        val bat = s.battery?.percent?.takeIf { it in 0..100 }
        val home = s.homePose
        val busy = s.activeControllerPeerId != null && s.activeControllerPeerId != peerId
        return ControlCommand.GimbalStatus(
            available = true,
            state = linkState,
            pan = pan,
            pitch = pitch,
            bat = bat,
            asleep = s.asleep,
            handleActive = s.handleActive,
            autoOp = s.autoOp,
            hasHome = home != null,
            homePan = home?.panMotorDeg?.takeIf { it.isFinite() }?.coerceIn(-180f, 180f),
            homePitch = home?.pitchDeg?.takeIf { it.isFinite() }?.coerceIn(-180f, 180f),
            speed = s.defaultSpeed.name,
            busy = busy,
            error = s.errorCode
        )
    }

    fun close() {
        clearLeaseAndStopDeadman(releaseSpeed = true)
        observersJob?.cancel()
        observersJob = null
        synchronized(lock) {
            unregisterBtReceiverLocked()
            gimbalInstance?.close()
            gimbalInstance = null
        }
        _attitude.value = null
        scope.cancel()
    }

    companion object {
        const val LOCAL_PEER_ID = "__local_settings__"
        const val DEFAULT_DEADMAN_TIMEOUT_MS = 450L
        const val DEFAULT_MIN_MOVE_INTERVAL_MS = 33L // ~30 Hz max burst guard
        const val DEFAULT_ATTITUDE_BROADCAST_INTERVAL_MS = 1_000L

        /**
         * Strictly keeps DJI Osmo Mobile / OM7 gimbal BLE devices and excludes unrelated
         * nearby BLE peripherals (e.g. headphones, watches, "Omron" monitors).
         */
        fun filterOm7ScanResults(devices: List<ScannedDevice>): List<ScannedDevice> {
            val filtered = devices.filter { d ->
                d.hasGimbalService ||
                    d.name.startsWith("OM7", ignoreCase = true) ||
                    d.name.contains("osmo", ignoreCase = true)
            }
            return Om7Gimbal.rankScanResults(filtered)
        }

        fun levelRollForMount(mountState: MountState): Float =
            if (mountState == MountState.PORTRAIT) -90f else -180f

        private val RAW_MAC_REGEX = Regex("\\b([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}):[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2})\\b")

        fun redactMacForLog(mac: String?): String {
            if (mac.isNullOrBlank()) return "none"
            val parts = mac.split(":")
            if (parts.size != 6) return "**:**:**"
            return "${parts[0]}:${parts[1]}:**:**:${parts[4]}:${parts[5]}"
        }

        fun redactMacsInText(text: String): String =
            RAW_MAC_REGEX.replace(text) { m ->
                "${m.groupValues[1]}:${m.groupValues[2]}:**:**:${m.groupValues[3]}:${m.groupValues[4]}"
            }

        internal fun mapAutoOp(op: OperationState): String = when (op) {
            is OperationState.Recentering -> ControlCommand.GimbalStatus.AUTO_OP_RECENTER
            is OperationState.MovingToPose -> ControlCommand.GimbalStatus.AUTO_OP_GO_HOME
            else -> ControlCommand.GimbalStatus.AUTO_OP_NONE
        }

        internal fun deriveErrorCode(
            info: ConnectionInfo,
            hasPermission: Boolean,
            transientError: String?
        ): String? = when {
            !hasPermission -> ControlCommand.GimbalStatus.ERROR_PERMISSION
            info.bluetoothOff -> ControlCommand.GimbalStatus.ERROR_BT_OFF
            info.sharedWithOtherApp -> ControlCommand.GimbalStatus.ERROR_SHARED_APP
            transientError != null -> transientError
            info.state == ConnectionState.ERROR -> ControlCommand.GimbalStatus.ERROR_CONNECT_FAILED
            else -> null
        }
    }
}

private class CamMonitorOm7Logger : Om7Logger {
    override fun log(level: Om7Logger.Level, subsystem: String, message: String, throwable: Throwable?) {
        val tag = "OM7/$subsystem"
        val safeMsg = Om7GimbalManager.redactMacsInText(message)
        when (level) {
            Om7Logger.Level.DEBUG -> AppLogger.d(tag, safeMsg)
            Om7Logger.Level.INFO -> AppLogger.i(tag, safeMsg)
            Om7Logger.Level.WARN -> AppLogger.w(tag, safeMsg)
            Om7Logger.Level.ERROR -> if (throwable != null) AppLogger.e(tag, safeMsg, throwable) else AppLogger.e(tag, safeMsg)
        }
    }
}
