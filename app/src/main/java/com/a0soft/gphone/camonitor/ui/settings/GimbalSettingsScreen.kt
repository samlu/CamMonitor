package com.a0soft.gphone.camonitor.ui.settings

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.a0soft.gphone.camonitor.CamMonitorApp
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.data.gimbal.GimbalManagerState
import com.a0soft.gphone.camonitor.data.gimbal.Om7GimbalManager
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.service.CameraMonitorService
import com.a0soft.gphone.camonitor.ui.gimbal.KeepaliveGimbalThumbstick
import com.a0soft.gphone.camonitor.ui.theme.StatusLive
import com.a0soft.gphone.camonitor.ui.theme.StatusWarning
import com.a0soft.gphone.om7ctl.om7.Om7Gimbal
import com.a0soft.gphone.om7ctl.om7.control.Attitude
import com.a0soft.gphone.om7ctl.om7.control.ConnectionState

@Composable
fun GimbalSettingsRoute(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val gimbalManager = remember { CamMonitorApp.instance.gimbalManager }
    val state by gimbalManager.uiState.collectAsState()
    val attitude by gimbalManager.attitude.collectAsState()
    var showScanDialog by remember { mutableStateOf(false) }
    var pendingEnableAfterPerm by remember { mutableStateOf(false) }
    var pendingScanAfterPerm by remember { mutableStateOf(false) }
    var permissionDeniedAttempted by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val grantedNow = gimbalManager.refreshPermissionState()
        val allGranted = result.isNotEmpty() && result.values.all { it } && grantedNow
        if (allGranted) {
            permissionDeniedAttempted = false
            if (pendingEnableAfterPerm) {
                pendingEnableAfterPerm = false
                gimbalManager.setEnabled(true)
            }
            if (pendingScanAfterPerm) {
                pendingScanAfterPerm = false
                showScanDialog = true
                gimbalManager.startScan()
            } else if (state.savedAddress != null) {
                gimbalManager.connectSavedIfEnabled()
            }
        } else {
            permissionDeniedAttempted = true
            pendingEnableAfterPerm = false
            pendingScanAfterPerm = false
        }
    }

    fun ensureBlePermissions(forScan: Boolean, onGranted: () -> Unit) {
        val missing = Om7Gimbal.missingPermissions(context)
        if (missing.isEmpty()) {
            permissionDeniedAttempted = false
            onGranted()
        } else {
            if (forScan) pendingScanAfterPerm = true else pendingEnableAfterPerm = true
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    LifecycleResumeEffect(Unit) {
        if (gimbalManager.refreshPermissionState()) {
            permissionDeniedAttempted = false
        }
        onPauseOrDispose {}
    }

    LaunchedEffect(Unit) {
        gimbalManager.refreshPermissionState()
        if (state.enabled && state.savedAddress != null && state.hasBlePermission) {
            gimbalManager.connectSavedIfEnabled()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val isConfigChange = (context as? Activity)?.isChangingConfigurations == true
            if (!isConfigChange) {
                gimbalManager.disconnectIfNotStreaming(CameraMonitorService.isRunning)
            }
        }
    }

    GimbalSettingsScreen(
        state = state,
        attitude = attitude,
        showPermissionDeniedBanner = !state.hasBlePermission && (state.enabled || permissionDeniedAttempted),
        onToggleEnabled = { enable ->
            if (enable) {
                ensureBlePermissions(forScan = false) {
                    gimbalManager.setEnabled(true)
                    gimbalManager.connectSavedIfEnabled()
                }
            } else {
                gimbalManager.setEnabled(false)
            }
        },
        onOpenScan = {
            ensureBlePermissions(forScan = true) {
                showScanDialog = true
                gimbalManager.startScan()
            }
        },
        onConnect = {
            ensureBlePermissions(forScan = false) {
                gimbalManager.connectSavedIfEnabled()
            }
        },
        onDisconnect = { gimbalManager.disconnectAsync(forget = false) },
        onForget = { gimbalManager.forgetDevice() },
        onToggleInvertPan = { gimbalManager.setAxisInvert(it, state.invertTilt) },
        onToggleInvertTilt = { gimbalManager.setAxisInvert(state.invertPan, it) },
        onToggleKeepBtConnected = { gimbalManager.setKeepBtConnected(it) },
        onSetHome = { gimbalManager.handleSetHome(Om7GimbalManager.LOCAL_PEER_ID) },
        onGoHome = { gimbalManager.handleGoHome(Om7GimbalManager.LOCAL_PEER_ID) },
        onClearHome = { gimbalManager.clearHomePose() },
        onTestMove = { yaw, pitch ->
            gimbalManager.handleMove(Om7GimbalManager.LOCAL_PEER_ID, yaw, pitch)
        },
        onTestStop = { gimbalManager.handleStop(Om7GimbalManager.LOCAL_PEER_ID) },
        onTestRecenter = { gimbalManager.handleRecenter(Om7GimbalManager.LOCAL_PEER_ID) },
        onOpenAppSettings = {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                // Ignore if Settings activity is unavailable
            }
        },
        onOpenBluetoothSettings = {
            val intent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                try {
                    context.startActivity(
                        Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                    // Ignore if Bluetooth Settings activity is unavailable
                }
            }
        },
        onBack = onBack
    )

    if (showScanDialog) {
        val isScanning = state.connectionInfo.state == ConnectionState.SCANNING
        AlertDialog(
            onDismissRequest = {
                gimbalManager.stopScan()
                showScanDialog = false
            },
            title = { Text(stringResource(R.string.gimbal_scan_title)) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isScanning) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text(
                                text = stringResource(R.string.gimbal_scanning_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (state.scannedOm7Devices.isEmpty()) {
                        Text(
                            text = stringResource(
                                if (isScanning) R.string.gimbal_scan_waiting else R.string.gimbal_scan_empty
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .selectableGroup(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(state.scannedOm7Devices, key = { it.address }) { dev ->
                                val displayName = dev.name.ifBlank { stringResource(R.string.gimbal_unnamed_device) }
                                val isSelected = dev.address.equals(state.savedAddress, ignoreCase = true)
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .selectable(
                                            selected = isSelected,
                                            role = Role.RadioButton,
                                            onClick = {
                                                showScanDialog = false
                                                gimbalManager.pairAndConnect(dev.address, displayName)
                                            }
                                        )
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        RadioButton(
                                            selected = isSelected,
                                            onClick = null
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = displayName,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.Medium
                                            )
                                            Text(
                                                text = Om7GimbalManager.redactMacForLog(dev.address),
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = FontFamily.Monospace
                                                ),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            text = "${dev.rssi} dBm",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { gimbalManager.startScan() }) {
                    Text(stringResource(R.string.gimbal_scan_again))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    gimbalManager.stopScan()
                    showScanDialog = false
                }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GimbalSettingsScreen(
    state: GimbalManagerState,
    attitude: Attitude?,
    showPermissionDeniedBanner: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onOpenScan: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
    onToggleInvertPan: (Boolean) -> Unit,
    onToggleInvertTilt: (Boolean) -> Unit,
    onToggleKeepBtConnected: (Boolean) -> Unit,
    onSetHome: () -> Unit,
    onGoHome: () -> Unit,
    onClearHome: () -> Unit,
    onTestMove: (Float, Float) -> Unit,
    onTestStop: () -> Unit,
    onTestRecenter: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onBack: () -> Unit
) {
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.gimbal_settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Enable switch card
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleEnabled(!state.enabled) }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.gimbal_enable_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.gimbal_enable_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = state.enabled,
                        onCheckedChange = onToggleEnabled
                    )
                }
            }

            // Missing BLE permission banner stays visible even while disabled after a denied attempt
            if (showPermissionDeniedBanner) {
                GimbalWarningBanner(
                    message = stringResource(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            R.string.gimbal_perm_nearby_rationale
                        } else {
                            R.string.gimbal_perm_location_rationale
                        }
                    ),
                    actionLabel = stringResource(R.string.permission_open_settings),
                    onAction = onOpenAppSettings
                )
            }

            if (state.enabled) {
                // Warning banners
                if (state.errorCode == ControlCommand.GimbalStatus.ERROR_BT_OFF) {
                    GimbalWarningBanner(
                        message = stringResource(R.string.gimbal_status_bt_off),
                        actionLabel = stringResource(R.string.gimbal_turn_on_bt),
                        onAction = onOpenBluetoothSettings
                    )
                }
                if (state.connectionInfo.sharedWithOtherApp) {
                    GimbalWarningBanner(
                        message = stringResource(R.string.gimbal_status_shared_app)
                    )
                }
                if (state.connectionInfo.bonded) {
                    GimbalWarningBanner(
                        message = stringResource(R.string.gimbal_bonded_warning)
                    )
                }
                if (state.isConnected && state.asleep) {
                    GimbalWarningBanner(
                        message = stringResource(R.string.gimbal_status_asleep)
                    )
                }

                // Connection card
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val isConnected = state.isConnected
                        val statusText = when {
                            isConnected -> stringResource(R.string.gimbal_status_connected)
                            state.connectionInfo.state == ConnectionState.CONNECTING ||
                                state.connectionInfo.state == ConnectionState.SETTING_UP ->
                                stringResource(R.string.gimbal_status_connecting)
                            state.savedAddress == null -> stringResource(R.string.gimbal_status_not_paired)
                            else -> stringResource(R.string.gimbal_status_offline)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = state.savedName ?: stringResource(R.string.gimbal_settings_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (state.savedAddress != null) {
                                        "$statusText · ${Om7GimbalManager.redactMacForLog(state.savedAddress)}"
                                    } else {
                                        statusText
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isConnected) StatusLive else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            state.battery?.let { bat ->
                                Text(
                                    text = "${bat.percent}%",
                                    style = MaterialTheme.typography.labelLarge.copy(
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        attitude?.let { att ->
                            val pan = att.panMotorDeg ?: att.yawDeg
                            Text(
                                text = "Pan ${"%.1f".format(pan)}° · Tilt ${"%.1f".format(att.pitchDeg)}°",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onOpenScan,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.BluetoothSearching, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.gimbal_scan_pair))
                            }
                            if (state.savedAddress != null) {
                                if (isConnected) {
                                    OutlinedButton(onClick = onDisconnect) {
                                        Text(stringResource(R.string.gimbal_disconnect))
                                    }
                                } else {
                                    FilledTonalButton(onClick = onConnect) {
                                        Text(stringResource(R.string.home_tile_connect_btn))
                                    }
                                }
                            }
                        }

                        if (state.savedAddress != null) {
                            TextButton(
                                onClick = onForget,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.gimbal_forget))
                            }
                        }
                    }
                }

                // Control Tuning, Home & Local Test Pad
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(stringResource(R.string.gimbal_invert_pan), style = MaterialTheme.typography.bodyLarge)
                            Switch(checked = state.invertPan, onCheckedChange = onToggleInvertPan)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(stringResource(R.string.gimbal_invert_tilt), style = MaterialTheme.typography.bodyLarge)
                            Switch(checked = state.invertTilt, onCheckedChange = onToggleInvertTilt)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.gimbal_keep_bt_connected_title),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = stringResource(R.string.gimbal_keep_bt_connected_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Switch(
                                checked = state.keepBtConnected,
                                onCheckedChange = onToggleKeepBtConnected
                            )
                        }

                        HorizontalDivider()

                        // Home pose section
                        val homeText = state.homePose?.let {
                            stringResource(
                                R.string.gimbal_home_saved_fmt,
                                "%.1f".format(it.panMotorDeg),
                                "%.1f".format(it.pitchDeg)
                            )
                        } ?: stringResource(R.string.gimbal_home_not_set)

                        Text(
                            text = homeText,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onSetHome,
                                enabled = state.isConnected && !state.asleep,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.gimbal_set_home))
                            }
                            FilledTonalButton(
                                onClick = onGoHome,
                                enabled = state.isConnected && !state.asleep && state.homePose != null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.gimbal_go_home))
                            }
                            if (state.homePose != null) {
                                TextButton(onClick = onClearHome) {
                                    Text(stringResource(R.string.gimbal_clear_home))
                                }
                            }
                        }

                        HorizontalDivider()

                        // Inline local test thumbstick
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.gimbal_test_pad_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            val livePanStr = attitude?.let { "%.1f°".format(it.panMotorDeg ?: it.yawDeg) } ?: "--°"
                            val liveTiltStr = attitude?.let { "%.1f°".format(it.pitchDeg) } ?: "--°"
                            Text(
                                text = "Pan $livePanStr · Tilt $liveTiltStr",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = if (state.isConnected && attitude != null) {
                                    StatusLive
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            KeepaliveGimbalThumbstick(
                                enabled = state.isConnected && !state.asleep && !state.handleActive,
                                onMove = onTestMove,
                                onStop = onTestStop,
                                onCenterHoldRecenter = onTestRecenter,
                                stickSize = 152.dp
                            )
                            Text(
                                text = stringResource(R.string.gimbal_center_hold_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GimbalWarningBanner(
    message: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = StatusWarning.copy(alpha = 0.14f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = StatusWarning, modifier = Modifier.size(18.dp))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusWarning
                )
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel, color = StatusWarning)
                }
            }
        }
    }
}
