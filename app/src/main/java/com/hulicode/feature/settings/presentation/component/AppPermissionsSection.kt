package com.hulicode.feature.settings.presentation.component

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import com.hulicode.core.ui.AdaptiveModalBottomSheet
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.feature.agent.domain.shizuku.ShizukuState
import com.hulicode.feature.agent.domain.phone.AccessibilityState
import com.hulicode.feature.agent.domain.phone.AccessibilityStatus
import com.hulicode.feature.agent.domain.phone.RootState
import com.hulicode.feature.agent.domain.selfadb.SelfAdbState
import com.hulicode.feature.agent.domain.selfadb.SelfAdbStatus
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.Bell
import compose.icons.feathericons.Download
import compose.icons.feathericons.EyeOff
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Monitor
import compose.icons.feathericons.Power
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Smartphone
import compose.icons.feathericons.Sun
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Wifi
import compose.icons.feathericons.Zap
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow

/**
 * 「软件权限」二级页：集中展示并管理系统级权限。
 * - 安装未知应用：展示授权状态，未授权点击跳转系统设置开启。
 * - 访问存储空间：展示授权状态，未授权点击申请运行时权限；已被永久拒绝时同样引导去系统设置。
 * - 忽略电池优化 / 自启动管理：跳转系统设置。
 * - Shizuku：展示 adb shell 授权状态，未就绪时点击安装/启动/申请授权。
 * - 无障碍服务：展示手机控制无障碍服务开关状态，点击跳转系统无障碍设置。
 * - Root 权限：展示 root 授权状态，点击检测/申请 root 授权。
 * 页面恢复（含从系统设置页或 Shizuku 应用返回）时刷新各权限状态。
 */
@Composable
internal fun AppPermissionsSection(
    shizukuState: ShizukuState,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRefreshShizuku: () -> Unit,
    accessibilityStatus: AccessibilityStatus,
    rootState: RootState,
    onOpenAccessibilitySettings: () -> Unit,
    onRefreshAccessibility: () -> Unit,
    autoRestoreEnabled: Boolean,
    writeSecureGranted: Boolean,
    onSetAutoRestoreEnabled: (Boolean) -> Unit,
    onGrantWriteSecureSettings: () -> Unit,
    selfAdbState: SelfAdbState,
    onStartSelfAdbPairing: () -> Unit,
    onManualSelfAdbPair: (Int, String) -> Unit,
    onConnectSelfAdbAndGrant: () -> Unit,
    onResetSelfAdbPairing: () -> Unit,
    onCheckRoot: () -> Unit
) {
    val context = LocalContext.current

    var apkInstallAllowed by remember { mutableStateOf(context.packageManager.canRequestPackageInstalls()) }
    var storageGranted by remember { mutableStateOf(checkStorageGranted(context)) }
    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    var showStorageDeniedDialog by remember { mutableStateOf(false) }
    var showSelfAdbDialog by remember { mutableStateOf(false) }
    var showSelfAdbManualDialog by remember { mutableStateOf(false) }

    // 从系统权限设置页返回时刷新状态。
    LifecycleResumeEffect(Unit) {
        apkInstallAllowed = context.packageManager.canRequestPackageInstalls()
        storageGranted = checkStorageGranted(context)
        batteryExempt = isIgnoringBatteryOptimizations(context)
        overlayAllowed = Settings.canDrawOverlays(context)
        onRefreshShizuku()
        onRefreshAccessibility()
        onPauseOrDispose { }
    }

    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        storageGranted = checkStorageGranted(context)
        // 被拒且系统不再弹授权框（永久拒绝）→ 引导去系统设置手动开启。
        val permanentlyDenied = result.filterValues { !it }.keys.any {
            !shouldShowRationale(context, it)
        }
        if (!storageGranted && permanentlyDenied) showStorageDeniedDialog = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_category_system_permissions))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Download,
                title = stringResource(R.string.settings_permission_apk_install),
                subtitle = stringResource(R.string.settings_permission_apk_install_desc),
                onClick = {
                    if (!apkInstallAllowed) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }
                    }
                },
                trailing = { PermissionStatusText(allowed = apkInstallAllowed) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Folder,
                title = stringResource(R.string.settings_permission_storage),
                subtitle = stringResource(R.string.settings_permission_storage_desc),
                onClick = {
                    if (!storageGranted) {
                        storageLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                            )
                        )
                    }
                },
                trailing = { PermissionStatusText(allowed = storageGranted) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.settings_permission_battery),
                subtitle = stringResource(R.string.settings_permission_battery_desc),
                onClick = { openBatteryOptimizationSettings(context) },
                trailing = { PermissionStatusText(allowed = batteryExempt) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_permission_overlay),
                subtitle = stringResource(R.string.settings_permission_overlay_desc),
                onClick = {
                    if (!overlayAllowed) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }
                    }
                },
                trailing = { PermissionStatusText(allowed = overlayAllowed) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Power,
                title = stringResource(R.string.settings_autostart_title),
                subtitle = stringResource(R.string.settings_autostart_subtitle),
                onClick = { OemAutoStartGuide.openAutoStartSettings(context) }
            )
            SettingsDivider()
            val shizukuAction: (() -> Unit)? = when (shizukuState) {
                ShizukuState.NOT_INSTALLED, ShizukuState.NOT_RUNNING -> onOpenShizuku
                ShizukuState.PERMISSION_DENIED -> onRequestShizukuPermission
                ShizukuState.READY -> null
            }
            SettingsRow(
                icon = FeatherIcons.Terminal,
                title = stringResource(R.string.settings_shizuku),
                subtitle = stringResource(shizukuState.hintRes()),
                onClick = shizukuAction,
                trailing = {
                    Text(
                        text = stringResource(shizukuState.statusRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Smartphone,
                title = stringResource(R.string.settings_permission_accessibility),
                subtitle = stringResource(
                    when {
                        accessibilityStatus.dropped ->
                            R.string.settings_permission_accessibility_dropped_desc
                        accessibilityStatus.state == AccessibilityState.ENABLED_NOT_CONNECTED ->
                            R.string.settings_permission_accessibility_rebinding_desc
                        accessibilityStatus.state == AccessibilityState.CONNECTED && !batteryExempt ->
                            // 已连接保活中但电池优化未豁免：厂商清理仍可能
                            // 杀进程关开关，明确引导补齐这一步。
                            R.string.settings_permission_accessibility_keepalive_desc
                        accessibilityStatus.state == AccessibilityState.CONNECTED ->
                            R.string.settings_permission_accessibility_connected_desc
                        else -> R.string.settings_permission_accessibility_desc
                    }
                ),
                onClick = onOpenAccessibilitySettings,
                trailing = {
                    Text(
                        text = stringResource(
                            when {
                                accessibilityStatus.dropped ->
                                    R.string.settings_permission_accessibility_status_dropped
                                accessibilityStatus.state == AccessibilityState.ENABLED_NOT_CONNECTED ->
                                    R.string.settings_permission_accessibility_status_rebinding
                                accessibilityStatus.state == AccessibilityState.CONNECTED ->
                                    R.string.settings_permission_granted
                                else -> R.string.settings_permission_denied
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                title = stringResource(R.string.settings_permission_accessibility_auto_restore),
                subtitle = when {
                    !autoRestoreEnabled -> stringResource(
                        R.string.settings_permission_accessibility_auto_restore_off_desc
                    )
                    writeSecureGranted -> stringResource(
                        R.string.settings_permission_accessibility_auto_restore_granted_desc
                    )
                    else -> stringResource(
                        R.string.settings_permission_accessibility_auto_restore_ungranted_desc,
                        context.packageName
                    )
                },
                onClick = if (writeSecureGranted) null else onGrantWriteSecureSettings,
                trailing = {
                    AppSwitch(
                        checked = autoRestoreEnabled,
                        onCheckedChange = onSetAutoRestoreEnabled
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Wifi,
                title = stringResource(R.string.settings_self_adb),
                subtitle = selfAdbState.message ?: stringResource(
                    when (selfAdbState.status) {
                        SelfAdbStatus.UNSUPPORTED ->
                            R.string.settings_self_adb_unsupported_desc
                        SelfAdbStatus.UNPAIRED ->
                            R.string.settings_self_adb_unpaired_desc
                        SelfAdbStatus.PAIRING ->
                            R.string.settings_self_adb_pairing_desc
                        SelfAdbStatus.PAIRED ->
                            R.string.settings_self_adb_paired_desc
                        SelfAdbStatus.CONNECTED ->
                            R.string.settings_self_adb_connected_desc
                        SelfAdbStatus.FAILED ->
                            R.string.settings_self_adb_unpaired_desc
                    }
                ),
                onClick = when (selfAdbState.status) {
                    SelfAdbStatus.UNSUPPORTED, SelfAdbStatus.PAIRING -> null
                    SelfAdbStatus.PAIRED, SelfAdbStatus.CONNECTED ->
                        onConnectSelfAdbAndGrant
                    else -> ({ showSelfAdbDialog = true })
                },
                trailing = {
                    Text(
                        text = stringResource(
                            when (selfAdbState.status) {
                                SelfAdbStatus.UNSUPPORTED ->
                                    R.string.settings_self_adb_status_unpaired
                                SelfAdbStatus.UNPAIRED ->
                                    R.string.settings_self_adb_status_unpaired
                                SelfAdbStatus.PAIRING ->
                                    R.string.settings_self_adb_status_pairing
                                SelfAdbStatus.PAIRED ->
                                    R.string.settings_self_adb_status_paired
                                SelfAdbStatus.CONNECTED ->
                                    R.string.settings_self_adb_status_connected
                                SelfAdbStatus.FAILED ->
                                    R.string.settings_self_adb_status_failed
                            }
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = stringResource(R.string.settings_permission_root),
                subtitle = stringResource(rootState.hintRes()),
                onClick = onCheckRoot,
                trailing = {
                    Text(
                        text = stringResource(rootState.statusRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
        }
    }

    if (showSelfAdbDialog) {
        AppAlertDialog(
            onDismissRequest = { showSelfAdbDialog = false },
            title = { Text(stringResource(R.string.settings_self_adb_dialog_title)) },
            text = { Text(stringResource(R.string.settings_self_adb_dialog_desc)) },
            confirmButton = {
                AppTextButton(onClick = {
                    showSelfAdbDialog = false
                    onStartSelfAdbPairing()
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        )
                    }
                }) { Text(stringResource(R.string.settings_self_adb_dialog_start)) }
            },
            dismissButton = {
                AppTextButton(onClick = {
                    showSelfAdbDialog = false
                    showSelfAdbManualDialog = true
                }) { Text(stringResource(R.string.settings_self_adb_dialog_manual)) }
            }
        )
    }

    if (showSelfAdbManualDialog) {
        var manualPort by remember { mutableStateOf("") }
        var manualCode by remember { mutableStateOf("") }
        AppAlertDialog(
            onDismissRequest = { showSelfAdbManualDialog = false },
            title = { Text(stringResource(R.string.settings_self_adb_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    OutlinedTextField(
                        value = manualPort,
                        onValueChange = { manualPort = it.filter { c -> c.isDigit() } },
                        label = { Text(stringResource(R.string.settings_self_adb_manual_port)) },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = manualCode,
                        onValueChange = {
                            manualCode = it.filter { c -> c.isDigit() }.take(6)
                        },
                        label = { Text(stringResource(R.string.settings_self_adb_manual_code)) },
                        singleLine = true
                    )
                    if (selfAdbState.status == SelfAdbStatus.PAIRED ||
                        selfAdbState.status == SelfAdbStatus.CONNECTED
                    ) {
                        AppTextButton(onClick = {
                            showSelfAdbManualDialog = false
                            onResetSelfAdbPairing()
                        }) { Text(stringResource(R.string.settings_self_adb_reset)) }
                    }
                }
            },
            confirmButton = {
                AppTextButton(
                    onClick = {
                        val port = manualPort.toIntOrNull()
                        if (port != null && manualCode.length == 6) {
                            showSelfAdbManualDialog = false
                            onManualSelfAdbPair(port, manualCode)
                        }
                    }
                ) { Text(stringResource(R.string.settings_self_adb_manual_submit)) }
            },
            dismissButton = {
                AppTextButton(onClick = { showSelfAdbManualDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    if (showStorageDeniedDialog) {
        PermissionDeniedDialog(
            title = stringResource(R.string.settings_permission_storage),
            message = stringResource(R.string.settings_permission_storage_denied_desc),
            onGoToSettings = { OemAutoStartGuide.openAppDetails(context) },
            onDismiss = { showStorageDeniedDialog = false }
        )
    }
}

/**
 * 「后台运行」二级页：保活、屏幕常亮、禁止截屏录屏、Agent 完成通知、实时通知等开关。
 * 需要通知权限的开关（保活、提示音、实时通知）开启前先检测并申请通知权限（Android 13+），
 * 系统不再弹授权框时弹窗引导去系统设置手动开启。
 */
@Composable
internal fun BackgroundRunSection(
    keepaliveEnabled: Boolean,
    onToggleKeepalive: (Boolean) -> Unit,
    screenOnEnabled: Boolean,
    onToggleScreenOn: (Boolean) -> Unit,
    screenCaptureBlocked: Boolean,
    onToggleScreenCaptureBlocked: (Boolean) -> Unit,
    agentSoundEnabled: Boolean,
    onToggleAgentSound: (Boolean) -> Unit,
    liveNotificationEnabled: Boolean,
    onToggleLiveNotification: (Boolean) -> Unit,
    approvalNotificationEnabled: Boolean,
    onToggleApprovalNotification: (Boolean) -> Unit
) {
    val context = LocalContext.current
    // 审批渠道状态不走 Flow：渠道被单独关掉/降为无声时审批通知静默失效，
    // 从系统设置返回时刷新并常驻引导行（应用级通知开关查不到渠道级关闭）。
    var approvalChannelBlocked by remember { mutableStateOf(approvalChannelBlocked(context)) }
    var notificationsOn by remember { mutableStateOf(notificationsGranted(context)) }
    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var showNotificationDeniedDialog by remember { mutableStateOf(false) }
    // 通知权限申请成功后要打开的目标开关回调。去系统设置开通知期间保留，
    // 回来 resume 时若已授予自动打开目标开关，不用用户再拨一次。
    var pendingNotificationToggle by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    LifecycleResumeEffect(Unit) {
        approvalChannelBlocked = approvalChannelBlocked(context)
        notificationsOn = notificationsGranted(context)
        batteryExempt = isIgnoringBatteryOptimizations(context)
        if (notificationsOn) {
            pendingNotificationToggle?.let { pending ->
                pendingNotificationToggle = null
                pending.invoke(true)
            }
        }
        onPauseOrDispose { }
    }
    var showNetworkGuide by remember { mutableStateOf(false) }

    // targetSdk 28 在 Android 13+ 上申请通知权限系统不弹框、直接回调 denied，
    // 此时只能引导用户去系统设置手动开启。
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val pending = pendingNotificationToggle
            pendingNotificationToggle = null
            notificationsOn = true
            pending?.invoke(true)
        } else {
            // pending 保留：弹窗去系统设置开启后，resume 时自动打开目标开关。
            showNotificationDeniedDialog = true
        }
    }

    fun toggleWithNotificationPermission(onToggle: (Boolean) -> Unit, enabled: Boolean) {
        if (!enabled || notificationsGranted(context)) {
            onToggle(enabled)
            return
        }
        pendingNotificationToggle = onToggle
        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // 后台三件套状态清单：通知权限/电池无限制/自启动此前拆在两页且
        // 后台页无状态，用户开关全开仍被厂商杀且无从自查。
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Bell,
                title = stringResource(R.string.settings_permission_notification_title),
                subtitle = stringResource(R.string.settings_permission_notification_desc),
                onClick = { openAppNotificationSettings(context) },
                trailing = { PermissionStatusText(allowed = notificationsOn) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.settings_permission_battery),
                subtitle = stringResource(R.string.settings_permission_battery_desc),
                onClick = { openBatteryOptimizationSettings(context) },
                trailing = { PermissionStatusText(allowed = batteryExempt) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Power,
                title = stringResource(R.string.settings_autostart_title),
                subtitle = stringResource(R.string.settings_autostart_subtitle),
                onClick = { OemAutoStartGuide.openAutoStartSettings(context) }
            )
        }
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                title = stringResource(R.string.settings_keepalive_title),
                subtitle = stringResource(R.string.settings_keepalive_subtitle),
                trailing = {
                    AppSwitch(
                        checked = keepaliveEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleKeepalive, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Sun,
                title = stringResource(R.string.settings_screen_on_title),
                subtitle = stringResource(R.string.settings_screen_on_subtitle),
                trailing = {
                    AppSwitch(
                        checked = screenOnEnabled,
                        onCheckedChange = onToggleScreenOn
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.EyeOff,
                title = stringResource(R.string.settings_screen_capture_block_title),
                subtitle = stringResource(R.string.settings_screen_capture_block_subtitle),
                trailing = {
                    AppSwitch(
                        checked = screenCaptureBlocked,
                        onCheckedChange = onToggleScreenCaptureBlocked
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Bell,
                title = stringResource(R.string.settings_agent_sound_title),
                subtitle = stringResource(R.string.settings_agent_sound_subtitle),
                trailing = {
                    AppSwitch(
                        checked = agentSoundEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleAgentSound, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Activity,
                title = stringResource(R.string.settings_live_notification_title),
                subtitle = stringResource(R.string.settings_live_notification_subtitle),
                trailing = {
                    AppSwitch(
                        checked = liveNotificationEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleLiveNotification, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = stringResource(R.string.settings_approval_notification_title),
                subtitle = stringResource(R.string.settings_approval_notification_subtitle),
                trailing = {
                    AppSwitch(
                        checked = approvalNotificationEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleApprovalNotification, enabled)
                        }
                    )
                }
            )
            if (approvalNotificationEnabled && approvalChannelBlocked) {
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Bell,
                    title = stringResource(R.string.settings_approval_channel_blocked),
                    subtitle = stringResource(R.string.settings_approval_channel_blocked_desc),
                    onClick = { openApprovalChannelSettings(context) }
                )
            }
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.settings_network_guide_title),
                subtitle = stringResource(R.string.settings_network_guide_subtitle),
                onClick = { showNetworkGuide = true }
            )
        }
    }

    if (showNetworkGuide) {
        NetworkGuideSheet(onDismiss = { showNetworkGuide = false })
    }

    if (showNotificationDeniedDialog) {
        PermissionDeniedDialog(
            title = stringResource(R.string.settings_permission_notification_title),
            message = stringResource(R.string.settings_permission_notification_denied_desc),
            onGoToSettings = { openAppNotificationSettings(context) },
            onDismiss = { showNotificationDeniedDialog = false },
            onCancel = {
                showNotificationDeniedDialog = false
                // 点取消才放弃待打开的开关；去设置路径 pending 保留等 resume。
                pendingNotificationToggle = null
            }
        )
    }
}

/** Shizuku 状态对应的右侧状态文字。 */
@StringRes
private fun ShizukuState.statusRes(): Int = when (this) {
    ShizukuState.NOT_INSTALLED -> R.string.settings_shizuku_status_not_installed
    ShizukuState.NOT_RUNNING -> R.string.settings_shizuku_status_not_running
    ShizukuState.PERMISSION_DENIED -> R.string.settings_shizuku_status_denied
    ShizukuState.READY -> R.string.settings_shizuku_status_ready
}

/** Shizuku 状态对应的副标题（点击提示）。 */
@StringRes
private fun ShizukuState.hintRes(): Int = when (this) {
    ShizukuState.NOT_INSTALLED -> R.string.settings_shizuku_hint_not_installed
    ShizukuState.NOT_RUNNING -> R.string.settings_shizuku_hint_not_running
    ShizukuState.PERMISSION_DENIED -> R.string.settings_shizuku_hint_denied
    ShizukuState.READY -> R.string.settings_shizuku_hint_ready
}

/** Root 状态对应的右侧状态文字。 */
@StringRes
private fun RootState.statusRes(): Int = when (this) {
    RootState.UNKNOWN -> R.string.settings_root_status_unknown
    RootState.UNAVAILABLE -> R.string.settings_root_status_unavailable
    RootState.DENIED -> R.string.settings_root_status_denied
    RootState.READY -> R.string.settings_root_status_ready
}

/** Root 状态对应的副标题（点击提示）。 */
@StringRes
private fun RootState.hintRes(): Int = when (this) {
    RootState.UNKNOWN -> R.string.settings_root_hint_unknown
    RootState.UNAVAILABLE -> R.string.settings_root_hint_unavailable
    RootState.DENIED -> R.string.settings_root_hint_denied
    RootState.READY -> R.string.settings_root_hint_ready
}

/** 权限无法通过系统弹框授予时，提醒用户去系统设置手动开启。 */
@Composable
private fun PermissionDeniedDialog(
    title: String,
    message: String,
    onGoToSettings: () -> Unit,
    onDismiss: () -> Unit,
    onCancel: () -> Unit = onDismiss
) {
    AppAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            AppTextButton(
                onClick = {
                    onDismiss()
                    onGoToSettings()
                }
            ) {
                Text(stringResource(R.string.common_go_to_settings))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onCancel) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** 审批渠道是否被关掉（重要性 NONE）或降为无声（低于 DEFAULT）：两种情况审批都不会弹窗提醒。 */
private fun approvalChannelBlocked(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    val importance = context.getSystemService(NotificationManager::class.java)
        ?.getNotificationChannel("agent_approval")?.importance ?: return false
    return importance < NotificationManager.IMPORTANCE_DEFAULT
}

/** 跳到系统设置里审批渠道页（低版本/渠道页不可用时退回应用通知设置）。 */
private fun openApprovalChannelSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channelIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, "agent_approval")
        if (runCatching { context.startActivity(channelIntent) }.isSuccess) return
    }
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        )
    }
}

/** Android 13+ 需通知权限；更低版本无需。 */
private fun notificationsGranted(context: android.content.Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

/** 系统是否还会为权限弹授权框（false 且未授予即永久拒绝）。 */
private fun shouldShowRationale(context: android.content.Context, permission: String): Boolean =
    (context as? android.app.Activity)?.shouldShowRequestPermissionRationale(permission) ?: false

/** 权限行右侧状态文字：已允许 / 未允许。 */
@Composable
private fun PermissionStatusText(allowed: Boolean) {
    Text(
        text = stringResource(
            if (allowed) R.string.settings_permission_granted else R.string.settings_permission_denied
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

private fun checkStorageGranted(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

/**
 * 打开电池优化设置：先直达本应用豁免请求框，厂商拦截/失败时回退到
 * 电池优化列表页，再失败回退应用详情。此前 runCatching 吞掉失败、
 * 已豁免点不动，用户无法核对厂商自己的「无限制」档位。
 */
private fun openBatteryOptimizationSettings(context: android.content.Context) {
    val request = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}")
    )
    if (runCatching { context.startActivity(request) }.isSuccess) return
    if (runCatching {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.isSuccess
    ) return
    OemAutoStartGuide.openAppDetails(context)
}

/** 打开应用通知设置页（比应用详情少一层，用户不用再找通知入口）。 */
private fun openAppNotificationSettings(context: android.content.Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    if (runCatching { context.startActivity(intent) }.isFailure) {
        OemAutoStartGuide.openAppDetails(context)
    }
}

private fun isIgnoringBatteryOptimizations(context: android.content.Context): Boolean {
    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

/** 「后台断网排查」指引：列出保活三件事与常见品牌的后台/省电设置路径。 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun NetworkGuideSheet(onDismiss: () -> Unit) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.settings_network_guide_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.settings_network_guide_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            listOf(
                R.string.settings_network_guide_step_keepalive,
                R.string.settings_network_guide_step_lock,
                R.string.settings_network_guide_step_battery,
                R.string.settings_network_guide_brand_huawei,
                R.string.settings_network_guide_brand_xiaomi,
                R.string.settings_network_guide_brand_oppo,
                R.string.settings_network_guide_brand_vivo,
                R.string.settings_network_guide_brand_samsung,
                R.string.settings_network_guide_more
            ).forEach { res ->
                Text(
                    text = stringResource(res),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}