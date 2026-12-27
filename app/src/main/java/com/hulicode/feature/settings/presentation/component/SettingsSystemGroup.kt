package com.hulicode.feature.settings.presentation.component

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hulicode.feature.settings.presentation.SettingsViewModel
import com.hulicode.feature.settings.presentation.PhoneControlViewModel
import com.hulicode.feature.settings.presentation.ShizukuViewModel
import com.hulicode.feature.agent.domain.permission.PermissionRule
import com.hulicode.feature.agent.domain.permission.PermissionScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** 权限规则 / 工具开关 / 应用权限分区渲染所需的只读数据。 */
internal data class SettingsSystemState(
    val viewModel: SettingsViewModel,
    val currentProjectName: String?,
    val globalRules: List<PermissionRule>,
    val projectRules: List<PermissionRule>,
    val projectRulesTrusted: Boolean = true,
    val disableSafetyInterception: Boolean,
    val toggleableToolNames: List<String>,
    val toggleableTools: List<Pair<String, String>> = emptyList()
)

@Composable
internal fun SettingsSystemGroupBody(
    current: SettingsSection,
    state: SettingsSystemState,
    ui: SettingsUiState
) {
    with(state) {
        with(ui) {
            when (current) {
                SettingsSection.Permissions -> PermissionsSection(
                    projectName = currentProjectName,
                    projectRules = projectRules,
                    projectRulesTrusted = projectRulesTrusted,
                    onTrustProjectRules = { viewModel.trustProjectRules() },
                    globalRules = globalRules,
                    disableSafetyInterception = disableSafetyInterception,
                    toggleableToolNames = toggleableToolNames,
                    toggleableTools = toggleableTools,
                    onSetToolEnabled = viewModel::setToolEnabled,
                    onDenyTool = viewModel::denyTool,
                    onToggleSafetyInterception = { viewModel.setDisableSafetyInterception(it) },
                    onDeleteProject = { viewModel.deleteProjectRule(it) },
                    onPromote = { viewModel.promoteRuleToGlobal(it) },
                    onDeleteGlobal = { viewModel.deleteGlobalRule(it) }
                )
                SettingsSection.AppPermissions -> {
                    val shizukuViewModel: ShizukuViewModel =
                        androidx.hilt.navigation.compose.hiltViewModel()
                    val shizukuState by shizukuViewModel.state.collectAsStateWithLifecycle()
                    val phoneControlViewModel: PhoneControlViewModel =
                        androidx.hilt.navigation.compose.hiltViewModel()
                    val accessibilityStatus by phoneControlViewModel.accessibilityStatus.collectAsStateWithLifecycle()
                    val rootState by phoneControlViewModel.rootState.collectAsStateWithLifecycle()
                    AppPermissionsSection(
                        shizukuState = shizukuState,
                        onRequestShizukuPermission = { shizukuViewModel.requestPermission() },
                        onOpenShizuku = { shizukuViewModel.openShizukuApp() },
                        onRefreshShizuku = { shizukuViewModel.refresh() },
                        accessibilityStatus = accessibilityStatus,
                        rootState = rootState,
                        onOpenAccessibilitySettings = phoneControlViewModel::openAccessibilitySettings,
                        onRefreshAccessibility = phoneControlViewModel::refreshAccessibility,
                        onCheckRoot = phoneControlViewModel::checkRoot
                    )
                }
                else -> {}
            }
        }
    }
}
