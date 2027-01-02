package com.a0soft.gphone.camonitor

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.viewmodel.compose.viewModel
import com.a0soft.gphone.camonitor.log.AppLogger
import com.a0soft.gphone.camonitor.service.CameraMonitorService
import com.a0soft.gphone.camonitor.ui.about.AboutScreen
import com.a0soft.gphone.camonitor.ui.camera.CameraModeScreen
import com.a0soft.gphone.camonitor.ui.common.LocaleHelper
import com.a0soft.gphone.camonitor.ui.common.UpdateNotificationHelper
import com.a0soft.gphone.camonitor.ui.devices.ManageDevicesScreen
import com.a0soft.gphone.camonitor.ui.home.AndroidHomePreferences
import com.a0soft.gphone.camonitor.ui.home.AndroidTelemetryDataSource
import com.a0soft.gphone.camonitor.ui.home.AndroidUpdateRepository
import com.a0soft.gphone.camonitor.ui.home.BroadcasterLaunchRoute
import com.a0soft.gphone.camonitor.ui.home.HomeRoute
import com.a0soft.gphone.camonitor.ui.home.HomeViewModel
import com.a0soft.gphone.camonitor.ui.home.StealthLaunchIntent
import com.a0soft.gphone.camonitor.ui.home.broadcasterLaunchRoute
import com.a0soft.gphone.camonitor.ui.log.LogViewerScreen
import com.a0soft.gphone.camonitor.ui.pairing.CameraPairingScreen
import com.a0soft.gphone.camonitor.ui.pairing.ViewerPairingScreen
import com.a0soft.gphone.camonitor.ui.settings.GimbalSettingsRoute
import com.a0soft.gphone.camonitor.ui.settings.SettingsRoute
import com.a0soft.gphone.camonitor.ui.theme.CamMonitorTheme
import com.a0soft.gphone.camonitor.ui.viewer.ViewerModeScreen
import kotlinx.coroutines.launch

enum class AppScreen {
    HOME,
    CAMERA_PAIRING,
    CAMERA_MODE,
    VIEWER_PAIRING,
    VIEWER_MODE,
    MANAGE_DEVICES,
    SETTINGS,
    GIMBAL_SETTINGS,
    LOGS,
    ABOUT
}

class MainActivity : ComponentActivity() {

    var deniedPermissions by mutableStateOf<List<String>>(emptyList())
    var showPermissionRationaleDialog by mutableStateOf(false)
    var isPermanentlyDenied by mutableStateOf(false)
    var pendingPermissionAction: (() -> Unit)? = null
    private var appWentToBackground = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val denied = result.filterValues { !it }.keys.toList()
        if (denied.isEmpty()) {
            showPermissionRationaleDialog = false
            deniedPermissions = emptyList()
            val action = pendingPermissionAction
            pendingPermissionAction = null
            action?.invoke()
        } else {
            deniedPermissions = denied
            isPermanentlyDenied = denied.any { isPermanentlyDenied(it) }
            showPermissionRationaleDialog = true
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.getLocalizedContext(newBase))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            LocaleHelper.applyCurrentLocale(this)
        }
    }

    private var currentLanguageTag: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        currentLanguageTag = LocaleHelper.getCurrentLanguageTag(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        checkStartupPermissions()

        setContent {
            CamMonitorTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    CamMonitorAppContent()
                }
            }
        }
    }

    override fun onDestroy() {
        // `isFinishing` filters out config-change recreations (the locale switch
        // calls recreate()), which are not the end of a session.
        // Also ensure background CameraMonitorService is not running before marking clean shutdown.
        if (isFinishing && !CameraMonitorService.isRunning) {
            AppLogger.markCleanShutdown("activity finished")
        }
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        appWentToBackground = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UpdateNotificationHelper.ACTION_SHOW_UPDATE) {
            UpdateNotificationHelper.dismissUpdateNotification(this)
        }
    }

    override fun onResume() {
        super.onResume()
        val latestTag = LocaleHelper.getCurrentLanguageTag(this)
        if (latestTag != currentLanguageTag) {
            currentLanguageTag = latestTag
            recreate()
            return
        }

        // Re-check permissions when reopening app from background
        if (appWentToBackground) {
            appWentToBackground = false
            val hadPending = pendingPermissionAction
            if (hadPending != null || showPermissionRationaleDialog) {
                val checkList = if (deniedPermissions.isNotEmpty()) deniedPermissions else getCameraPermissions()
                val needed = checkList.filter {
                    ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
                }
                deniedPermissions = needed
                if (needed.isEmpty()) {
                    showPermissionRationaleDialog = false
                    pendingPermissionAction = null
                    hadPending?.invoke()
                } else {
                    isPermanentlyDenied = needed.any { isPermanentlyDenied(it) }
                }
            }
        } else if (deniedPermissions.isNotEmpty()) {
            val stillDenied = deniedPermissions.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            deniedPermissions = stillDenied
            if (stillDenied.isEmpty()) {
                showPermissionRationaleDialog = false
                val action = pendingPermissionAction
                pendingPermissionAction = null
                action?.invoke()
            }
        }
    }

    companion object {
        /**
         * Stable R8-safe serialization keys for screens whose UI state is safe to restore
         * across Activity recreation (e.g. locale switch on Settings). Transient live-session
         * screens are intentionally omitted.
         */
        private val RESTORABLE_SCREEN_KEYS = mapOf(
            AppScreen.HOME to "home",
            AppScreen.MANAGE_DEVICES to "manage_devices",
            AppScreen.SETTINGS to "settings",
            AppScreen.GIMBAL_SETTINGS to "gimbal_settings",
            AppScreen.LOGS to "logs",
            AppScreen.ABOUT to "about"
        )
        private val KEY_TO_RESTORABLE_SCREEN =
            RESTORABLE_SCREEN_KEYS.entries.associate { (screen, key) -> key to screen }

        fun saveSafeBackStack(stack: List<AppScreen>): List<String> =
            stack.mapNotNull { RESTORABLE_SCREEN_KEYS[it] }

        fun restoreSafeBackStack(savedKeys: List<String>): List<AppScreen> {
            val restored = savedKeys.mapNotNull { KEY_TO_RESTORABLE_SCREEN[it] }
            if (restored.isEmpty()) return listOf(AppScreen.HOME)
            return if (restored.first() == AppScreen.HOME) restored else listOf(AppScreen.HOME) + restored
        }

        const val API_LEVEL_LOCAL_NETWORK_PROTECTION = 37
        @SuppressLint("InlinedApi")
        const val PERMISSION_ACCESS_LOCAL_NETWORK = Manifest.permission.ACCESS_LOCAL_NETWORK

        /**
         * Permissions required for Camera Mode, Camera Pairing, and startup checks.
         * On Android 17 (API 37+), ACCESS_LOCAL_NETWORK is required for same-LAN WebRTC ICE.
         */
        @SuppressLint("InlinedApi")
        fun requiredCameraPermissions(sdkInt: Int): List<String> {
            val permissions = mutableListOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO
            )
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (sdkInt >= API_LEVEL_LOCAL_NETWORK_PROTECTION) {
                permissions.add(PERMISSION_ACCESS_LOCAL_NETWORK)
            }
            return permissions
        }

        /**
         * Runtime permissions required by Viewer Mode for direct same-LAN WebRTC P2P streaming.
         */
        fun requiredViewerPermissions(sdkInt: Int): List<String> =
            if (sdkInt >= API_LEVEL_LOCAL_NETWORK_PROTECTION) {
                listOf(PERMISSION_ACCESS_LOCAL_NETWORK)
            } else {
                emptyList()
            }

        /**
         * Permissions requested when a Viewer scans a Camera QR code (and transitions into Viewer Mode).
         */
        fun requiredViewerPairingPermissions(sdkInt: Int): List<String> =
            listOf(Manifest.permission.CAMERA) + requiredViewerPermissions(sdkInt)
    }

    fun getCameraPermissions(): List<String> = requiredCameraPermissions(Build.VERSION.SDK_INT)

    fun getViewerPermissions(): List<String> = requiredViewerPermissions(Build.VERSION.SDK_INT)

    private fun getViewerPairingPermissions(): List<String> =
        requiredViewerPairingPermissions(Build.VERSION.SDK_INT).filter { perm ->
            perm != PERMISSION_ACCESS_LOCAL_NETWORK || !isPermanentlyDenied(perm)
        }

    fun isPermanentlyDenied(permission: String): Boolean {
        val prefs = getSharedPreferences("cammonitor_ui_prefs", MODE_PRIVATE)
        val hasRequested = prefs.getBoolean("has_requested_$permission", false)
        return hasRequested && !ActivityCompat.shouldShowRequestPermissionRationale(this, permission)
    }

    fun markPermissionsRequested(permissions: List<String>) {
        val prefs = getSharedPreferences("cammonitor_ui_prefs", MODE_PRIVATE)
        prefs.edit {
            permissions.forEach { putBoolean("has_requested_$it", true) }
        }
    }

    fun checkStartupPermissions() {
        val needed = getCameraPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            deniedPermissions = needed
            val permanentlyDenied = needed.any { isPermanentlyDenied(it) }
            isPermanentlyDenied = permanentlyDenied
            if (permanentlyDenied) {
                showPermissionRationaleDialog = true
            } else {
                markPermissionsRequested(needed)
                permissionLauncher.launch(needed.toTypedArray())
            }
        } else {
            deniedPermissions = emptyList()
            showPermissionRationaleDialog = false
        }
    }

    fun checkAndRequestPermissions(
        required: List<String>,
        onGranted: () -> Unit
    ) {
        val needed = required.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            onGranted()
        } else {
            pendingPermissionAction = onGranted
            deniedPermissions = needed
            val permanentlyDenied = needed.any { isPermanentlyDenied(it) }
            isPermanentlyDenied = permanentlyDenied
            if (permanentlyDenied) {
                showPermissionRationaleDialog = true
            } else {
                markPermissionsRequested(needed)
                permissionLauncher.launch(needed.toTypedArray())
            }
        }
    }

    @Composable
    private fun CamMonitorAppContent() {
        val backStack = rememberSaveable(
            saver = listSaver(
                save = { stack -> saveSafeBackStack(stack) },
                restore = { keys -> restoreSafeBackStack(keys).toMutableStateList() }
            )
        ) { mutableStateListOf(AppScreen.HOME) }
        val currentScreen = backStack.lastOrNull() ?: AppScreen.HOME
        val securityRepo = remember { CamMonitorApp.instance.securityRepository }
        var selectedCameraDeviceId by remember { mutableStateOf<String?>(null) }
        val stealthIntent = remember { StealthLaunchIntent() }
        val homeViewModel: HomeViewModel = viewModel(
            factory = HomeViewModel.provideFactory(
                securityRepo = securityRepo,
                preferencesDataSource = remember { AndroidHomePreferences(applicationContext) },
                telemetryDataSource = remember { AndroidTelemetryDataSource(applicationContext) },
                updateRepository = remember { AndroidUpdateRepository(applicationContext) },
                peerCloser = { deviceId ->
                    CamMonitorApp.instance.webRtcManager.closePeer(deviceId)
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        try {
                            CamMonitorApp.instance.signalingClient.refreshSubscriptions()
                        } catch (_: Exception) {}
                    }
                }
            )
        )

        fun navigateTo(screen: AppScreen) {
            backStack.add(screen)
        }

        fun navigateBack() {
            if (backStack.size > 1) {
                val popped = backStack.removeAt(backStack.size - 1)
                if (popped == AppScreen.CAMERA_MODE || popped == AppScreen.CAMERA_PAIRING) {
                    // Never let a stealth request leak into a later, unrelated camera launch.
                    stealthIntent.clear()
                }
                if (popped == AppScreen.CAMERA_MODE) {
                    val stopIntent = Intent(this@MainActivity, CameraMonitorService::class.java)
                    stopService(stopIntent)
                } else if (popped == AppScreen.VIEWER_MODE) {
                    if (!CameraMonitorService.isRunning) {
                        CamMonitorApp.instance.webRtcManager.closeAll()
                    }
                }
            } else {
                finish()
            }
        }

        androidx.activity.compose.BackHandler(enabled = backStack.size > 1) {
            navigateBack()
        }

        when (currentScreen) {
            AppScreen.HOME -> {
                HomeRoute(
                    viewModel = homeViewModel,
                    onStartCameraMode = { stealth ->
                        checkAndRequestPermissions(getCameraPermissions()) {
                            // Stealth intent survives the pairing detour so the camera still starts dark afterwards.
                            stealthIntent.request(stealth)
                            when (broadcasterLaunchRoute(securityRepo.getPairedViewers().size)) {
                                BroadcasterLaunchRoute.PAIR_VIEWER_FIRST -> navigateTo(AppScreen.CAMERA_PAIRING)
                                BroadcasterLaunchRoute.START_CAMERA -> navigateTo(AppScreen.CAMERA_MODE)
                            }
                        }
                    },
                    onPairNewViewer = {
                        checkAndRequestPermissions(getCameraPermissions()) {
                            stealthIntent.clear()
                            navigateTo(AppScreen.CAMERA_PAIRING)
                        }
                    },
                    onStartViewerMode = { deviceId ->
                        val viewerPerms = getViewerPermissions().filter {
                            ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED &&
                                !isPermanentlyDenied(it)
                        }
                        if (viewerPerms.isNotEmpty()) {
                            checkAndRequestPermissions(viewerPerms) {
                                selectedCameraDeviceId = deviceId
                                navigateTo(AppScreen.VIEWER_MODE)
                            }
                        } else {
                            selectedCameraDeviceId = deviceId
                            navigateTo(AppScreen.VIEWER_MODE)
                        }
                    },
                    onPairNewCamera = {
                        checkAndRequestPermissions(getViewerPairingPermissions()) {
                            navigateTo(AppScreen.VIEWER_PAIRING)
                        }
                    },
                    onOpenPairedDevices = { navigateTo(AppScreen.MANAGE_DEVICES) },
                    onOpenSettings = { navigateTo(AppScreen.SETTINGS) }
                )
            }
            AppScreen.CAMERA_PAIRING -> {
                CameraPairingScreen(
                    onPairingSuccess = {
                        if (backStack.isNotEmpty()) backStack.removeAt(backStack.size - 1)
                        backStack.add(AppScreen.CAMERA_MODE)
                    },
                    onCancel = { navigateBack() }
                )
            }
            AppScreen.CAMERA_MODE -> {
                CameraModeScreen(
                    initialLocked = stealthIntent.pending,
                    onExitCameraMode = {
                        navigateBack()
                    }
                )
            }
            AppScreen.VIEWER_PAIRING -> {
                ViewerPairingScreen(
                    onPairingSuccess = { pairedCamId ->
                        selectedCameraDeviceId = pairedCamId
                        if (backStack.isNotEmpty()) backStack.removeAt(backStack.size - 1)
                        backStack.add(AppScreen.VIEWER_MODE)
                    },
                    onCancel = { navigateBack() }
                )
            }
            AppScreen.VIEWER_MODE -> {
                key(selectedCameraDeviceId) {
                    ViewerModeScreen(
                        selectedDeviceId = selectedCameraDeviceId,
                        onExitViewerMode = { navigateBack() }
                    )
                }
            }
            AppScreen.MANAGE_DEVICES -> {
                ManageDevicesScreen(
                    onPairNewViewer = {
                        checkAndRequestPermissions(getCameraPermissions()) {
                            stealthIntent.clear()
                            navigateTo(AppScreen.CAMERA_PAIRING)
                        }
                    },
                    onPairNewCamera = {
                        checkAndRequestPermissions(getViewerPairingPermissions()) {
                            navigateTo(AppScreen.VIEWER_PAIRING)
                        }
                    },
                    onBack = { navigateBack() }
                )
            }
            AppScreen.SETTINGS -> {
                SettingsRoute(
                    onOpenGimbal = { navigateTo(AppScreen.GIMBAL_SETTINGS) },
                    onOpenLogs = { navigateTo(AppScreen.LOGS) },
                    onOpenAbout = { navigateTo(AppScreen.ABOUT) },
                    onBack = { navigateBack() }
                )
            }
            AppScreen.GIMBAL_SETTINGS -> {
                GimbalSettingsRoute(
                    onBack = { navigateBack() }
                )
            }
            AppScreen.LOGS -> {
                LogViewerScreen(
                    onBack = { navigateBack() }
                )
            }
            AppScreen.ABOUT -> {
                AboutScreen(
                    onBack = { navigateBack() }
                )
            }
        }

        if (showPermissionRationaleDialog && deniedPermissions.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = {
                    showPermissionRationaleDialog = false
                    pendingPermissionAction = null
                },
                title = {
                    Text(stringResource(R.string.permission_dialog_title))
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (deniedPermissions.contains(Manifest.permission.CAMERA)) {
                            Text(stringResource(R.string.permission_camera_reason))
                        }
                        if (deniedPermissions.contains(Manifest.permission.RECORD_AUDIO)) {
                            Text(stringResource(R.string.permission_audio_reason))
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            deniedPermissions.contains(Manifest.permission.POST_NOTIFICATIONS)
                        ) {
                            Text(stringResource(R.string.permission_notification_reason))
                        }
                        if (Build.VERSION.SDK_INT >= API_LEVEL_LOCAL_NETWORK_PROTECTION &&
                            deniedPermissions.contains(PERMISSION_ACCESS_LOCAL_NETWORK)
                        ) {
                            Text(stringResource(R.string.permission_local_network_reason))
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (isPermanentlyDenied) {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", packageName, null)
                                }
                                startActivity(intent)
                            } else {
                                markPermissionsRequested(deniedPermissions)
                                permissionLauncher.launch(deniedPermissions.toTypedArray())
                            }
                        }
                    ) {
                        Text(
                            if (isPermanentlyDenied) stringResource(R.string.permission_open_settings)
                            else stringResource(R.string.permission_grant)
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showPermissionRationaleDialog = false
                            pendingPermissionAction = null
                        }
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    }
}
