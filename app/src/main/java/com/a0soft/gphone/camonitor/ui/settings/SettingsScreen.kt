package com.a0soft.gphone.camonitor.ui.settings

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.a0soft.gphone.camonitor.BuildConfig
import com.a0soft.gphone.camonitor.CamMonitorApp
import com.a0soft.gphone.camonitor.R
import com.a0soft.gphone.camonitor.data.model.ControlCommand
import com.a0soft.gphone.camonitor.ui.common.LocaleHelper
import com.a0soft.gphone.camonitor.ui.theme.CamMonitorTheme
import com.a0soft.gphone.om7ctl.om7.control.ConnectionState

private val GroupOuterRadius = 20.dp
private val GroupInnerRadius = 4.dp
private val GroupItemSpacing = 2.dp

/**
 * Pure helper mapping a persisted language tag to the localized label resource ID
 * displayed in the Settings screen subtitle and Language Picker dialog.
 */
fun languageLabelResId(languageTag: String): Int = when (LocaleHelper.normalizeLanguageTag(languageTag)) {
    LocaleHelper.LANGUAGE_FOLLOW_SYSTEM -> R.string.language_system_default
    LocaleHelper.LANGUAGE_EN -> R.string.language_english
    LocaleHelper.LANGUAGE_ZH_CN -> R.string.language_simplified_chinese
    LocaleHelper.LANGUAGE_ZH_TW -> R.string.language_traditional_chinese
    LocaleHelper.LANGUAGE_JA -> R.string.language_japanese
    else -> R.string.language_system_default
}

/**
 * Returns the segmented card corner shape for an item inside a grouped Settings section
 * (Material 3 Expressive grouped-list aesthetic).
 */
internal fun settingsGroupItemShape(index: Int, count: Int): Shape {
    if (count <= 1) return RoundedCornerShape(GroupOuterRadius)
    return when (index) {
        0 -> RoundedCornerShape(
            topStart = GroupOuterRadius,
            topEnd = GroupOuterRadius,
            bottomStart = GroupInnerRadius,
            bottomEnd = GroupInnerRadius
        )
        count - 1 -> RoundedCornerShape(
            topStart = GroupInnerRadius,
            topEnd = GroupInnerRadius,
            bottomStart = GroupOuterRadius,
            bottomEnd = GroupOuterRadius
        )
        else -> RoundedCornerShape(GroupInnerRadius)
    }
}

@Composable
fun SettingsRoute(
    onOpenGimbal: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenAbout: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val currentLanguageTag = remember(context) { LocaleHelper.getCurrentLanguageTag(context) }
    val gimbalState by remember { CamMonitorApp.instance.gimbalManager.uiState }.collectAsState()
    val deviceName = gimbalState.savedName ?: stringResource(R.string.gimbal_unnamed_device)
    val gimbalSubtitle = when {
        !gimbalState.enabled -> stringResource(R.string.gimbal_summary_off)
        gimbalState.savedAddress == null -> stringResource(R.string.gimbal_status_not_paired)
        gimbalState.errorCode == ControlCommand.GimbalStatus.ERROR_SHARED_APP ->
            stringResource(R.string.gimbal_status_shared_app)
        gimbalState.connectionInfo.state == ConnectionState.CONNECTED -> {
            val bat = gimbalState.battery?.percent?.let { " · $it%" } ?: ""
            "$deviceName · ${stringResource(R.string.gimbal_status_connected)}$bat"
        }
        gimbalState.connectionInfo.state == ConnectionState.CONNECTING ||
            gimbalState.connectionInfo.state == ConnectionState.SETTING_UP ->
            "$deviceName · ${stringResource(R.string.gimbal_status_connecting)}"
        else -> stringResource(R.string.gimbal_settings_subtitle_offline, deviceName)
    }

    SettingsScreen(
        currentLanguageTag = currentLanguageTag,
        versionName = BuildConfig.VERSION_NAME,
        gimbalSubtitle = gimbalSubtitle,
        onChangeLanguage = { tag -> LocaleHelper.setLanguage(context, tag) },
        onOpenSystemLanguageSettings = { LocaleHelper.openSystemLanguageSettings(context) },
        onOpenGimbal = onOpenGimbal,
        onOpenLogs = onOpenLogs,
        onOpenAbout = onOpenAbout,
        onBack = onBack
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    currentLanguageTag: String,
    versionName: String,
    gimbalSubtitle: String = "",
    onChangeLanguage: (String) -> Unit,
    onOpenSystemLanguageSettings: () -> Unit,
    onOpenGimbal: () -> Unit = {},
    onOpenLogs: () -> Unit,
    onOpenAbout: () -> Unit,
    onBack: () -> Unit
) {
    var showLanguageDialog by remember { mutableStateOf(false) }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.settings_title),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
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
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            SettingsSectionHeader(title = stringResource(R.string.settings_section_general))

            Column(verticalArrangement = Arrangement.spacedBy(GroupItemSpacing)) {
                SettingsGroupItem(
                    title = stringResource(R.string.language_picker_title),
                    subtitle = stringResource(languageLabelResId(currentLanguageTag)),
                    shape = settingsGroupItemShape(index = 0, count = 2),
                    showChevron = false,
                    onClick = { showLanguageDialog = true }
                )
                SettingsGroupItem(
                    title = stringResource(R.string.system_logs),
                    subtitle = stringResource(R.string.settings_logs_desc),
                    shape = settingsGroupItemShape(index = 1, count = 2),
                    showChevron = true,
                    onClick = onOpenLogs
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            SettingsSectionHeader(title = stringResource(R.string.settings_section_hardware))

            Column(verticalArrangement = Arrangement.spacedBy(GroupItemSpacing)) {
                SettingsGroupItem(
                    title = stringResource(R.string.gimbal_settings_title),
                    subtitle = gimbalSubtitle.ifEmpty { stringResource(R.string.gimbal_summary_off) },
                    shape = settingsGroupItemShape(index = 0, count = 1),
                    showChevron = true,
                    onClick = onOpenGimbal
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            SettingsSectionHeader(title = stringResource(R.string.settings_section_about))

            Column(verticalArrangement = Arrangement.spacedBy(GroupItemSpacing)) {
                SettingsGroupItem(
                    title = stringResource(R.string.about_title),
                    subtitle = stringResource(R.string.about_version, versionName),
                    shape = settingsGroupItemShape(index = 0, count = 1),
                    showChevron = true,
                    onClick = onOpenAbout
                )
            }
        }
    }

    if (showLanguageDialog) {
        val normalizedCurrentTag = LocaleHelper.normalizeLanguageTag(currentLanguageTag)

        AlertDialog(
            onDismissRequest = { showLanguageDialog = false },
            title = { Text(stringResource(R.string.language_picker_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val options = listOf(
                        LocaleHelper.LANGUAGE_FOLLOW_SYSTEM to stringResource(R.string.language_system_default),
                        LocaleHelper.LANGUAGE_ZH_CN to stringResource(R.string.language_simplified_chinese),
                        LocaleHelper.LANGUAGE_ZH_TW to stringResource(R.string.language_traditional_chinese),
                        LocaleHelper.LANGUAGE_EN to stringResource(R.string.language_english),
                        LocaleHelper.LANGUAGE_JA to stringResource(R.string.language_japanese)
                    )

                    Column(modifier = Modifier.selectableGroup()) {
                        options.forEach { (tag, label) ->
                            val isSelected = normalizedCurrentTag == tag
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .selectable(
                                        selected = isSelected,
                                        role = Role.RadioButton,
                                        onClick = {
                                            showLanguageDialog = false
                                            if (tag != normalizedCurrentTag) {
                                                onChangeLanguage(tag)
                                            }
                                        }
                                    )
                                    .padding(horizontal = 8.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = null
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(text = label, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        TextButton(
                            onClick = {
                                showLanguageDialog = false
                                onOpenSystemLanguageSettings()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.language_open_system_settings))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showLanguageDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
    )
}

@Composable
private fun SettingsGroupItem(
    title: String,
    subtitle: String? = null,
    shape: Shape,
    showChevron: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (showChevron) {
                Spacer(modifier = Modifier.width(12.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    CamMonitorTheme {
        SettingsScreen(
            currentLanguageTag = LocaleHelper.LANGUAGE_FOLLOW_SYSTEM,
            versionName = "2.0.3",
            onChangeLanguage = {},
            onOpenSystemLanguageSettings = {},
            onOpenLogs = {},
            onOpenAbout = {},
            onBack = {}
        )
    }
}
