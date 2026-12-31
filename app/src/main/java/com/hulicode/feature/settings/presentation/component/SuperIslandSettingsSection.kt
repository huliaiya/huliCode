package com.hulicode.feature.settings.presentation.component

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.theme.semanticColors
import com.hulicode.core.ui.AppSwitch
import com.hulicode.core.ui.LocalBottomBarClearance
import com.hulicode.core.ui.SettingsDivider
import com.hulicode.core.ui.SettingsGroup
import com.hulicode.core.ui.SettingsGroupHeader
import com.hulicode.core.ui.SettingsRow
import com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings

/**
 * 超级岛专页：系统超级岛/流体云与小狐狸悬浮窗的全部设置聚合在此，
 * 偏好设置里不再重复放置。持久化 key 与默认值不变（超级岛默认开、悬浮窗默认关）。
 */
@Composable
internal fun SuperIslandSettingsSection(
    superIslandEnabled: Boolean = true,
    onToggleSuperIsland: (Boolean) -> Unit = {},
    floatingWindowSettings: FloatingWindowSettings = FloatingWindowSettings(),
    onToggleFloatingWindow: (Boolean) -> Unit = {},
    onSetFloatingWindowSizeDp: (Int) -> Unit = {},
    onSetFloatingWindowOpacityPercent: (Int) -> Unit = {},
    onToggleFloatingWindowOnlyBackground: (Boolean) -> Unit = {},
    onToggleFloatingWindowEdgeDock: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowText: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowStatusDot: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowContextInfo: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowSshInfo: (Boolean) -> Unit = {},
    onToggleFloatingWindowShowRemoteStatsInfo: (Boolean) -> Unit = {}
) {
    var editingFloatingSize by remember { mutableStateOf(false) }
    var editingFloatingOpacity by remember { mutableStateOf(false) }
    val context = LocalContext.current

    // 权限状态不走 Flow：从系统设置返回时必须刷新，否则显示过期状态。
    var notificationsGranted by remember { mutableStateOf(notificationsOk(context)) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var canPromote by remember { mutableStateOf(canPostPromoted(context)) }
    LifecycleResumeEffect(Unit) {
        notificationsGranted = notificationsOk(context)
        overlayGranted = Settings.canDrawOverlays(context)
        canPromote = canPostPromoted(context)
        onPauseOrDispose { }
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsGranted = notificationsOk(context)
        if (!granted) openAppNotificationSettings(context)
    }
    fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openAppNotificationSettings(context)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl + LocalBottomBarClearance.current),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_super_island_system_group))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_super_island),
                subtitle = stringResource(R.string.settings_super_island_desc),
                trailing = {
                    AppSwitch(
                        checked = superIslandEnabled,
                        onCheckedChange = { enabled ->
                            onToggleSuperIsland(enabled)
                            // 超级岛默认开但没通知权限时系统静默丢弃、无岛也无提示：
                            // 开启时主动申请，仍未授予则下方常驻引导行。
                            if (enabled && !notificationsGranted) requestNotifications()
                        }
                    )
                }
            )
            if (superIslandEnabled && !notificationsGranted) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_notification_permission),
                    subtitle = stringResource(R.string.settings_notification_permission_desc),
                    onClick = { requestNotifications() }
                )
            }
            // OPPO 流体云/Android 16 实时更新权限引导：未允许提升通知时点这里去系统设置开。
            if (Build.VERSION.SDK_INT >= 36) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_live_update_permission),
                    subtitle = stringResource(
                        if (canPromote) R.string.settings_live_update_permission_granted
                        else R.string.settings_live_update_permission_desc
                    ),
                    onClick = {
                        val promotion = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        runCatching { context.startActivity(promotion) }.onFailure {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                )
                            }
                        }
                    }
                )
            }
            // vivo/iQOO 原子岛与小米焦点通知的系统侧开关引导（按品牌只显示对应行）。
            val brandNames = listOfNotNull(Build.MANUFACTURER, Build.BRAND)
                .joinToString(" ").lowercase()
            if ("vivo" in brandNames || "iqoo" in brandNames) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_vivo_atomic_island),
                    subtitle = stringResource(R.string.settings_vivo_atomic_island_desc),
                    onClick = { openAppNotificationSettings(context) }
                )
            }
            if ("xiaomi" in brandNames || "redmi" in brandNames || "poco" in brandNames) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_xiaomi_focus_notification),
                    subtitle = stringResource(R.string.settings_xiaomi_focus_notification_desc),
                    onClick = { openAppNotificationSettings(context) }
                )
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_floating_window))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.settings_floating_window),
                subtitle = stringResource(R.string.settings_floating_window_desc),
                trailing = {
                    AppSwitch(
                        checked = floatingWindowSettings.enabled,
                        onCheckedChange = { enabled ->
                            onToggleFloatingWindow(enabled)
                            if (enabled && !Settings.canDrawOverlays(context)) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + context.packageName)
                                        )
                                    )
                                }
                            }
                        }
                    )
                }
            )
            if (floatingWindowSettings.enabled) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_permission),
                    subtitle = stringResource(
                        if (overlayGranted) {
                            R.string.settings_floating_window_permission_granted
                        } else {
                            R.string.settings_floating_window_permission_desc
                        }
                    ),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + context.packageName)
                                )
                            )
                        }
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_size),
                    subtitle = stringResource(R.string.settings_floating_window_size_desc),
                    onClick = { editingFloatingSize = true },
                    trailing = {
                        Text(
                            text = stringResource(
                                R.string.settings_floating_window_size_value,
                                floatingWindowSettings.sizeDp
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.semanticColors.subtleText
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_opacity),
                    onClick = { editingFloatingOpacity = true },
                    trailing = {
                        Text(
                            text = stringResource(
                                R.string.settings_percent_value,
                                floatingWindowSettings.opacityPercent
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.semanticColors.subtleText
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_only_background),
                    subtitle = stringResource(R.string.settings_floating_window_only_background_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.onlyInBackground,
                            onCheckedChange = onToggleFloatingWindowOnlyBackground
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_edge_dock),
                    subtitle = stringResource(R.string.settings_floating_window_edge_dock_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.edgeDockEnabled,
                            onCheckedChange = onToggleFloatingWindowEdgeDock
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_text),
                    subtitle = stringResource(R.string.settings_floating_window_show_text_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showText,
                            onCheckedChange = onToggleFloatingWindowShowText
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_status_dot),
                    subtitle = stringResource(R.string.settings_floating_window_show_status_dot_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showStatusDot,
                            onCheckedChange = onToggleFloatingWindowShowStatusDot
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_context_info),
                    subtitle = stringResource(R.string.settings_floating_window_show_context_info_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showContextInfo,
                            onCheckedChange = onToggleFloatingWindowShowContextInfo
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_ssh_info),
                    subtitle = stringResource(R.string.settings_floating_window_show_ssh_info_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showSshInfo,
                            onCheckedChange = onToggleFloatingWindowShowSshInfo
                        )
                    }
                )
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.settings_floating_window_show_remote_stats_info),
                    subtitle = stringResource(R.string.settings_floating_window_show_remote_stats_info_desc),
                    trailing = {
                        AppSwitch(
                            checked = floatingWindowSettings.showRemoteStatsInfo,
                            onCheckedChange = onToggleFloatingWindowShowRemoteStatsInfo
                        )
                    }
                )
            }
        }
    }

    if (editingFloatingSize) {
        NumberInputDialog(
            title = stringResource(R.string.settings_floating_window_size),
            initialValue = floatingWindowSettings.sizeDp,
            hint = stringResource(R.string.settings_floating_window_size_hint),
            minValue = FloatingWindowSettings.MIN_SIZE_DP,
            maxValue = FloatingWindowSettings.MAX_SIZE_DP,
            onConfirm = {
                onSetFloatingWindowSizeDp(it)
                editingFloatingSize = false
            },
            onDismiss = { editingFloatingSize = false }
        )
    }

    if (editingFloatingOpacity) {
        NumberInputDialog(
            title = stringResource(R.string.settings_floating_window_opacity),
            initialValue = floatingWindowSettings.opacityPercent,
            hint = stringResource(R.string.settings_floating_window_opacity_hint),
            minValue = FloatingWindowSettings.MIN_OPACITY_PERCENT,
            maxValue = FloatingWindowSettings.MAX_OPACITY_PERCENT,
            onConfirm = {
                onSetFloatingWindowOpacityPercent(it)
                editingFloatingOpacity = false
            },
            onDismiss = { editingFloatingOpacity = false }
        )
    }
}

/** 与 appControl 共用同一判定（core.util.SuperIslandPermissions）。 */
private fun notificationsOk(context: Context): Boolean =
    com.hulicode.core.util.SuperIslandPermissions.notificationsGranted(context)

private fun canPostPromoted(context: Context): Boolean =
    com.hulicode.core.util.SuperIslandPermissions.canPostPromotedNotifications(context)

private fun openAppNotificationSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        )
    }
}
