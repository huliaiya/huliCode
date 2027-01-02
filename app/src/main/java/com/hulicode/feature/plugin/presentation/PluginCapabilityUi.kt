package com.hulicode.feature.plugin.presentation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import com.hulicode.core.ui.AppTextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hulicode.R
import com.hulicode.core.theme.Spacing
import com.hulicode.core.ui.AppAlertDialog
import com.hulicode.core.ui.AppSwitch
import com.hulicode.feature.plugin.domain.InstalledPlugin
import com.hulicode.feature.plugin.domain.PluginCapability
import com.hulicode.feature.plugin.domain.declaredCapabilities
import com.hulicode.feature.plugin.domain.grantedCapabilities

@StringRes
internal fun PluginCapability.labelRes(): Int = when (this) {
    PluginCapability.DECLARATIVE -> R.string.plugins_capability_declarative
    PluginCapability.RUNTIME -> R.string.plugins_capability_runtime
    PluginCapability.HOOK_TRANSFORM -> R.string.plugins_capability_hook_transform
    PluginCapability.MCP -> R.string.plugins_capability_mcp
    PluginCapability.MCP_STDIO -> R.string.plugins_capability_mcp_stdio
    PluginCapability.MODEL_ACCESS -> R.string.plugins_capability_model_access
    PluginCapability.EXECUTION_BACKEND -> R.string.plugins_capability_execution_backend
    PluginCapability.WORKFLOW -> R.string.plugins_capability_workflow
    PluginCapability.EXTERNAL_SESSION -> R.string.plugins_capability_external_session
    PluginCapability.LANGUAGE_SERVER -> R.string.plugins_capability_language_server
    PluginCapability.FILE_ACCESS -> R.string.plugins_capability_file_access
    PluginCapability.CHAT_ACCESS -> R.string.plugins_capability_chat_access
    PluginCapability.CLIPBOARD -> R.string.plugins_capability_clipboard
    PluginCapability.TOOL_EXECUTION -> R.string.plugins_capability_tool_execution
    PluginCapability.NETWORK -> R.string.plugins_capability_network
    PluginCapability.PROVIDER_MANAGEMENT -> R.string.plugins_capability_provider_management
    PluginCapability.PORT_FORWARDING -> R.string.plugins_capability_port_forwarding
}

@StringRes
internal fun PluginCapability.descRes(): Int = when (this) {
    PluginCapability.DECLARATIVE -> R.string.plugins_capability_declarative_desc
    PluginCapability.RUNTIME -> R.string.plugins_capability_runtime_desc
    PluginCapability.HOOK_TRANSFORM -> R.string.plugins_capability_hook_transform_desc
    PluginCapability.MCP -> R.string.plugins_capability_mcp_desc
    PluginCapability.MCP_STDIO -> R.string.plugins_capability_mcp_stdio_desc
    PluginCapability.MODEL_ACCESS -> R.string.plugins_capability_model_access_desc
    PluginCapability.EXECUTION_BACKEND -> R.string.plugins_capability_execution_backend_desc
    PluginCapability.WORKFLOW -> R.string.plugins_capability_workflow_desc
    PluginCapability.EXTERNAL_SESSION -> R.string.plugins_capability_external_session_desc
    PluginCapability.LANGUAGE_SERVER -> R.string.plugins_capability_language_server_desc
    PluginCapability.FILE_ACCESS -> R.string.plugins_capability_file_access_desc
    PluginCapability.CHAT_ACCESS -> R.string.plugins_capability_chat_access_desc
    PluginCapability.CLIPBOARD -> R.string.plugins_capability_clipboard_desc
    PluginCapability.TOOL_EXECUTION -> R.string.plugins_capability_tool_execution_desc
    PluginCapability.NETWORK -> R.string.plugins_capability_network_desc
    PluginCapability.PROVIDER_MANAGEMENT -> R.string.plugins_capability_provider_management_desc
    PluginCapability.PORT_FORWARDING -> R.string.plugins_capability_port_forwarding_desc
}

/**
 * 启用确认清单：逐项列出该包声明的能力，低危随启用生效，
 * 高危逐项开关且默认关（已有同包授权时预填当前状态）。
 */
@Composable
internal fun PluginEnableCapabilityDialog(
    plugin: InstalledPlugin,
    onDismiss: () -> Unit,
    onConfirm: (Set<PluginCapability>) -> Unit
) {
    val declared = remember(plugin.id, plugin.record.archiveSha256) {
        declaredCapabilities(plugin.content)
    }
    var selected by remember(plugin.id, plugin.record.archiveSha256) {
        mutableStateOf(
            declared.filterNot { it.highRisk }.toSet() +
                plugin.grantedCapabilities().filter { it.highRisk }
        )
    }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugins_capability_enable_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = stringResource(R.string.plugins_capability_enable_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                declared.forEach { capability ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(capability.labelRes()),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(capability.descRes()),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (capability.highRisk) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        if (capability.highRisk) {
                            AppSwitch(
                                checked = capability in selected,
                                onCheckedChange = { checked ->
                                    selected = if (checked) {
                                        selected + capability
                                    } else {
                                        selected - capability
                                    }
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            AppTextButton(onClick = { onConfirm(selected) }) {
                Text(stringResource(R.string.plugins_capability_enable_confirm))
            }
        },
        dismissButton = {
            AppTextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** 详情页高危能力逐项开关行（默认关，开关即写绑定当前包的授权）。 */
@Composable
internal fun PluginCapabilityGrantRow(
    plugin: InstalledPlugin,
    capability: PluginCapability,
    onSetGranted: (PluginCapability, Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(capability.labelRes()),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(capability.descRes()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        AppSwitch(
            checked = capability in plugin.grantedCapabilities(),
            onCheckedChange = { onSetGranted(capability, it) },
            enabled = plugin.isActive
        )
    }
}
