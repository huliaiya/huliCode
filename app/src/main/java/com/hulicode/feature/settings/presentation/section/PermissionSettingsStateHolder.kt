package com.hulicode.feature.settings.presentation.section

import com.hulicode.feature.agent.domain.permission.PermissionDecision
import com.hulicode.feature.agent.domain.permission.PermissionRule
import com.hulicode.feature.agent.domain.permission.PermissionRulesRepository
import com.hulicode.feature.agent.domain.permission.PermissionScope
import com.hulicode.feature.agent.domain.permission.isUserToggleableTool
import com.hulicode.feature.agent.domain.tool.ToolRegistry
import com.hulicode.feature.settings.data.repository.ToolSafetySettingsRepository
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@ViewModelScoped
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PermissionSettingsStateHolder @Inject constructor(
    private val permissionRulesRepository: PermissionRulesRepository,
    private val toolSafetySettingsRepository: ToolSafetySettingsRepository,
    private val toolRegistry: ToolRegistry
) : SectionStateHolder() {
    private val _globalRules = MutableStateFlow<List<PermissionRule>>(emptyList())
    val globalRules: StateFlow<List<PermissionRule>> = _globalRules.asStateFlow()

    private val _projectRules = MutableStateFlow<List<PermissionRule>>(emptyList())
    val projectRules: StateFlow<List<PermissionRule>> = _projectRules.asStateFlow()

    /** 当前项目 ALLOW 规则是否已获用户信任（未信任时不生效，设置页展示确认入口）。 */
    private val _projectRulesTrusted = MutableStateFlow(true)
    val projectRulesTrusted: StateFlow<Boolean> = _projectRulesTrusted.asStateFlow()

    lateinit var currentProjectName: StateFlow<String?>
        private set

    private val _disableSafetyInterception = MutableStateFlow(false)
    val disableSafetyInterception: StateFlow<Boolean> = _disableSafetyInterception.asStateFlow()

    override fun onAttached() {
        currentProjectName = permissionRulesRepository.currentProjectNameFlow
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

        viewModelScope.launch {
            permissionRulesRepository.globalRulesFlow.collectLatest {
                _globalRules.value = it
            }
        }

        viewModelScope.launch {
            permissionRulesRepository.currentProjectRulesFlow.collectLatest {
                _projectRules.value = it
                _projectRulesTrusted.value = permissionRulesRepository.isCurrentProjectTrusted()
            }
        }

        viewModelScope.launch {
            toolSafetySettingsRepository.disableSafetyInterceptionFlow.collectLatest {
                _disableSafetyInterception.value = it
            }
        }
    }

    fun deleteGlobalRule(rule: PermissionRule) {
        viewModelScope.launch { permissionRulesRepository.removeGlobalRule(rule) }
    }

    fun deleteProjectRule(rule: PermissionRule) {
        val name = currentProjectName.value ?: return
        viewModelScope.launch { permissionRulesRepository.removeProjectRule(name, rule) }
    }

    /** 用户确认信任当前项目规则集（绑定当前授权文件内容，文件再被改即失效）。 */
    fun trustProjectRules() {
        viewModelScope.launch {
            permissionRulesRepository.trustCurrentProject()
            _projectRulesTrusted.value = permissionRulesRepository.isCurrentProjectTrusted()
        }
    }

    fun promoteRuleToGlobal(rule: PermissionRule) {
        val name = currentProjectName.value ?: return
        viewModelScope.launch { permissionRulesRepository.promoteToGlobal(name, rule) }
    }

    fun setDisableSafetyInterception(disabled: Boolean) {
        viewModelScope.launch { toolSafetySettingsRepository.setDisableSafetyInterception(disabled) }
    }

    /** 当前已注册、可在工具开关中配置的内置工具名（按注册顺序）。 */
    fun toggleableToolNames(): List<String> =
        toolRegistry.getAvailableTools().map { it.name }.filter(::isUserToggleableTool)

    /** 工具管理列表：可开关的自带工具（名称+说明，默认全部打开）。 */
    fun toggleableTools(): List<Pair<String, String>> =
        toolRegistry.getAvailableTools()
            .filter { isUserToggleableTool(it.name) }
            .map { it.name to it.description }

    /** 工具管理开关：关闭写全局整工具禁止规则（不下发给 AI），打开移除该规则。 */
    fun setToolEnabled(toolName: String, enabled: Boolean) {
        val rule = PermissionRule(toolName, PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        viewModelScope.launch {
            if (enabled) permissionRulesRepository.removeGlobalRule(rule)
            else permissionRulesRepository.add(PermissionScope.GLOBAL, rule)
        }
    }

    /** 添加一条整工具禁止规则：被禁止的工具不下发给模型。取消禁止即在规则列表里删除该条。 */
    fun denyTool(scope: PermissionScope, toolName: String) {
        val rule = PermissionRule(toolName, PermissionRule.WHOLE_TOOL, PermissionDecision.DENY)
        viewModelScope.launch { permissionRulesRepository.add(scope, rule) }
    }
}
