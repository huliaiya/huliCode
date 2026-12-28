package com.hulicode.feature.settings.presentation.component

import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import com.hulicode.core.ui.ListSelectionState
import com.hulicode.R
import com.hulicode.core.ui.MarkdownRenderCache
import com.hulicode.feature.agent.domain.mcp.McpScope
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.mcp.McpServerEntry
import com.hulicode.feature.agent.domain.prompt.PromptFragment
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderProfile
import com.hulicode.feature.settings.presentation.SkillUiEntry
import com.hulicode.feature.agent.domain.skill.SkillScope
import com.hulicode.feature.settings.presentation.SubAgentUiEntry
import com.hulicode.core.plugin.PluginPage
import com.hulicode.feature.settings.plugin.PluginDevProjectRef
import com.hulicode.feature.settings.plugin.PluginStoreItemRef
import kotlinx.coroutines.launch
import com.hulicode.feature.settings.data.local.ProviderPreset
import android.content.Context
import androidx.compose.runtime.MutableState
import kotlinx.coroutines.CoroutineScope

/**
 * 设置页的本地 UI 状态：分区栈、弹层开关、编辑目标与列表多选状态。
 *
 * 状态仍由 SettingsScreen 创建并持有，子 Composable 通过同一实例读写，不额外复制。
 * 各字段用显式 MutableState 背靠 + getter/setter，不用属性委托，避免委托运算符解析歧义。
 */
internal class SettingsUiState(
    private val context: Context,
    private val appearanceScope: CoroutineScope,
    resetAppearanceState: MutableState<Boolean>
) {
    private val resetAppearance: MutableState<Boolean> = resetAppearanceState

    private val sectionState: MutableState<SettingsSection> = mutableStateOf(SettingsSection.Menu)
    var section: SettingsSection
        get() = sectionState.value
        set(value) {
            sectionState.value = value
        }
    private val logReturnSectionState: MutableState<SettingsSection> = mutableStateOf(SettingsSection.Menu)
    var logReturnSection: SettingsSection
        get() = logReturnSectionState.value
        set(value) {
            logReturnSectionState.value = value
        }
    private val appearanceBusyState: MutableState<Boolean> = mutableStateOf(false)
    var appearanceBusy: Boolean
        get() = appearanceBusyState.value
        set(value) {
            appearanceBusyState.value = value
        }
    private val editingProviderState: MutableState<AIProviderConfig?> = mutableStateOf<AIProviderConfig?>(null)
    var editingProvider: AIProviderConfig?
        get() = editingProviderState.value
        set(value) {
            editingProviderState.value = value
        }
    private val showAddProviderSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showAddProviderSheet: Boolean
        get() = showAddProviderSheetState.value
        set(value) {
            showAddProviderSheetState.value = value
        }
    private val providerPresetPrefillState: MutableState<ProviderPreset?> = mutableStateOf<ProviderPreset?>(null)
    var providerPresetPrefill: ProviderPreset?
        get() = providerPresetPrefillState.value
        set(value) {
            providerPresetPrefillState.value = value
        }
    private val providerProfilePrefillState: MutableState<ProviderProfile?> = mutableStateOf<ProviderProfile?>(null)
    var providerProfilePrefill: ProviderProfile?
        get() = providerProfilePrefillState.value
        set(value) {
            providerProfilePrefillState.value = value
        }
    private val showMcpDialogState: MutableState<Boolean> = mutableStateOf(false)
    var showMcpDialog: Boolean
        get() = showMcpDialogState.value
        set(value) {
            showMcpDialogState.value = value
        }
    private val editingMcpState: MutableState<McpServerEntry?> = mutableStateOf<McpServerEntry?>(null)
    var editingMcp: McpServerEntry?
        get() = editingMcpState.value
        set(value) {
            editingMcpState.value = value
        }
    /** 预设添加（如 GitHub 官方 MCP）的预填配置；与 editingMcp 区分，保存按新增处理。 */
    private val mcpPrefillState: MutableState<McpServerConfig?> = mutableStateOf<McpServerConfig?>(null)
    var mcpPrefill: McpServerConfig?
        get() = mcpPrefillState.value
        set(value) {
            mcpPrefillState.value = value
        }
    private val showMcpAddSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showMcpAddSheet: Boolean
        get() = showMcpAddSheetState.value
        set(value) {
            showMcpAddSheetState.value = value
        }
    private val showMcpJsonImportState: MutableState<Boolean> = mutableStateOf(false)
    var showMcpJsonImport: Boolean
        get() = showMcpJsonImportState.value
        set(value) {
            showMcpJsonImportState.value = value
        }
    private val mcpAddScopeState: MutableState<McpScope> = mutableStateOf(McpScope.PROJECT)
    var mcpAddScope: McpScope
        get() = mcpAddScopeState.value
        set(value) {
            mcpAddScopeState.value = value
        }
    private val selectedSkillState: MutableState<SkillUiEntry?> = mutableStateOf<SkillUiEntry?>(null)
    var selectedSkill: SkillUiEntry?
        get() = selectedSkillState.value
        set(value) {
            selectedSkillState.value = value
        }
    private val skillToDeleteState: MutableState<SkillUiEntry?> = mutableStateOf<SkillUiEntry?>(null)
    var skillToDelete: SkillUiEntry?
        get() = skillToDeleteState.value
        set(value) {
            skillToDeleteState.value = value
        }
    private val showResetPromptsState: MutableState<Boolean> = mutableStateOf(false)
    var showResetPrompts: Boolean
        get() = showResetPromptsState.value
        set(value) {
            showResetPromptsState.value = value
        }
    private val promptEditTargetState: MutableState<PromptEditTarget?> = mutableStateOf<PromptEditTarget?>(null)
    var promptEditTarget: PromptEditTarget?
        get() = promptEditTargetState.value
        set(value) {
            promptEditTargetState.value = value
        }
    private val selectedPromptState: MutableState<PromptFragment?> = mutableStateOf<PromptFragment?>(null)
    var selectedPrompt: PromptFragment?
        get() = selectedPromptState.value
        set(value) {
            selectedPromptState.value = value
        }
    private val showPromptsAnnouncementState: MutableState<Boolean> = mutableStateOf(false)
    var showPromptsAnnouncement: Boolean
        get() = showPromptsAnnouncementState.value
        set(value) {
            showPromptsAnnouncementState.value = value
        }
    private val promptEditorReturnState: MutableState<SettingsSection> = mutableStateOf(SettingsSection.Prompts)
    var promptEditorReturn: SettingsSection
        get() = promptEditorReturnState.value
        set(value) {
            promptEditorReturnState.value = value
        }
    private val editingSkillState: MutableState<SkillUiEntry?> = mutableStateOf<SkillUiEntry?>(null)
    var editingSkill: SkillUiEntry?
        get() = editingSkillState.value
        set(value) {
            editingSkillState.value = value
        }
    private val skillEditorReturnState: MutableState<SettingsSection> = mutableStateOf(SettingsSection.Skills)
    var skillEditorReturn: SettingsSection
        get() = skillEditorReturnState.value
        set(value) {
            skillEditorReturnState.value = value
        }
    private val pendingSkillNameState: MutableState<String?> = mutableStateOf<String?>(null)
    var pendingSkillName: String?
        get() = pendingSkillNameState.value
        set(value) {
            pendingSkillNameState.value = value
        }
    private val showSkillAddSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showSkillAddSheet: Boolean
        get() = showSkillAddSheetState.value
        set(value) {
            showSkillAddSheetState.value = value
        }
    private val skillImportScopeState: MutableState<SkillScope> = mutableStateOf(SkillScope.GLOBAL)
    var skillImportScope: SkillScope
        get() = skillImportScopeState.value
        set(value) {
            skillImportScopeState.value = value
        }
    private val selectedPluginIdState: MutableState<String?> = mutableStateOf<String?>(null)
    var selectedPluginId: String?
        get() = selectedPluginIdState.value
        set(value) {
            selectedPluginIdState.value = value
        }
    private val selectedStoreItemState: MutableState<PluginStoreItemRef?> = mutableStateOf<PluginStoreItemRef?>(null)
    var selectedStoreItem: PluginStoreItemRef?
        get() = selectedStoreItemState.value
        set(value) {
            selectedStoreItemState.value = value
        }
    private val selectedDevProjectState: MutableState<PluginDevProjectRef?> = mutableStateOf<PluginDevProjectRef?>(null)
    var selectedDevProject: PluginDevProjectRef?
        get() = selectedDevProjectState.value
        set(value) {
            selectedDevProjectState.value = value
        }
    private val showPluginSettingsSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showPluginSettingsSheet: Boolean
        get() = showPluginSettingsSheetState.value
        set(value) {
            showPluginSettingsSheetState.value = value
        }
    private val showPluginUninstallConfirmState: MutableState<Boolean> = mutableStateOf(false)
    var showPluginUninstallConfirm: Boolean
        get() = showPluginUninstallConfirmState.value
        set(value) {
            showPluginUninstallConfirmState.value = value
        }
    private val activePluginPageState: MutableState<PluginPage?> = mutableStateOf<PluginPage?>(null)
    var activePluginPage: PluginPage?
        get() = activePluginPageState.value
        set(value) {
            activePluginPageState.value = value
        }
    private val selectedSubAgentState: MutableState<SubAgentUiEntry?> = mutableStateOf<SubAgentUiEntry?>(null)
    var selectedSubAgent: SubAgentUiEntry?
        get() = selectedSubAgentState.value
        set(value) {
            selectedSubAgentState.value = value
        }
    private val subAgentToDeleteState: MutableState<SubAgentUiEntry?> = mutableStateOf<SubAgentUiEntry?>(null)
    var subAgentToDelete: SubAgentUiEntry?
        get() = subAgentToDeleteState.value
        set(value) {
            subAgentToDeleteState.value = value
        }
    private val editingSubAgentState: MutableState<SubAgentUiEntry?> = mutableStateOf<SubAgentUiEntry?>(null)
    var editingSubAgent: SubAgentUiEntry?
        get() = editingSubAgentState.value
        set(value) {
            editingSubAgentState.value = value
        }
    private val subAgentEditorReturnState: MutableState<SettingsSection> = mutableStateOf(SettingsSection.SubAgents)
    var subAgentEditorReturn: SettingsSection
        get() = subAgentEditorReturnState.value
        set(value) {
            subAgentEditorReturnState.value = value
        }
    private val pendingSubAgentNameState: MutableState<String?> = mutableStateOf<String?>(null)
    var pendingSubAgentName: String?
        get() = pendingSubAgentNameState.value
        set(value) {
            pendingSubAgentNameState.value = value
        }
    private val showContainerAddSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showContainerAddSheet: Boolean
        get() = showContainerAddSheetState.value
        set(value) {
            showContainerAddSheetState.value = value
        }
    private val showContainerAnnouncementState: MutableState<Boolean> = mutableStateOf(false)
    var showContainerAnnouncement: Boolean
        get() = showContainerAnnouncementState.value
        set(value) {
            showContainerAnnouncementState.value = value
        }
    private val showImageSourceSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showImageSourceSheet: Boolean
        get() = showImageSourceSheetState.value
        set(value) {
            showImageSourceSheetState.value = value
        }
    private val showBackgroundSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showBackgroundSheet: Boolean
        get() = showBackgroundSheetState.value
        set(value) {
            showBackgroundSheetState.value = value
        }
    private val showLanguageSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showLanguageSheet: Boolean
        get() = showLanguageSheetState.value
        set(value) {
            showLanguageSheetState.value = value
        }
    private val showResetTokenStatsState: MutableState<Boolean> = mutableStateOf(false)
    var showResetTokenStats: Boolean
        get() = showResetTokenStatsState.value
        set(value) {
            showResetTokenStatsState.value = value
        }
    private val showLogLevelSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showLogLevelSheet: Boolean
        get() = showLogLevelSheetState.value
        set(value) {
            showLogLevelSheetState.value = value
        }
    private val showLogShareMenuState: MutableState<Boolean> = mutableStateOf(false)
    var showLogShareMenu: Boolean
        get() = showLogShareMenuState.value
        set(value) {
            showLogShareMenuState.value = value
        }
    private val showLogMoreMenuState: MutableState<Boolean> = mutableStateOf(false)
    var showLogMoreMenu: Boolean
        get() = showLogMoreMenuState.value
        set(value) {
            showLogMoreMenuState.value = value
        }
    private val showLogPathDialogState: MutableState<Boolean> = mutableStateOf(false)
    var showLogPathDialog: Boolean
        get() = showLogPathDialogState.value
        set(value) {
            showLogPathDialogState.value = value
        }
    private val clearLogsConfirmCurrentOnlyState: MutableState<Boolean?> = mutableStateOf<Boolean?>(null)
    var clearLogsConfirmCurrentOnly: Boolean?
        get() = clearLogsConfirmCurrentOnlyState.value
        set(value) {
            clearLogsConfirmCurrentOnlyState.value = value
        }
    private val showTerminalSettingsSheetState: MutableState<Boolean> = mutableStateOf(false)
    var showTerminalSettingsSheet: Boolean
        get() = showTerminalSettingsSheetState.value
        set(value) {
            showTerminalSettingsSheetState.value = value
        }

    var showResetAppearance: Boolean
        get() = resetAppearance.value
        set(value) {
            resetAppearance.value = value
        }

    // 各列表页的多选状态：顶栏「多选」开关在本页 Scaffold 里，所以状态必须提到这里统一持有。
    // 用普通 map（非 snapshot）新建容器，避免在组合期写快照状态；Compose 状态在 ListSelectionState 内部。
    private val listSelections = mutableMapOf<SettingsSection, ListSelectionState>()

    val subAgentMarkdownCache = MarkdownRenderCache()
    val skillMarkdownCache = MarkdownRenderCache()

    fun selectionFor(target: SettingsSection): ListSelectionState =
        listSelections.getOrPut(target) { ListSelectionState() }

    fun updateAppearance(
        errorRes: Int = R.string.appearance_pack_apply_failed,
        action: suspend () -> Boolean
    ) {
        if (appearanceBusy) return
        appearanceBusy = true
        appearanceScope.launch {
            try {
                if (!action()) Toast.makeText(context, errorRes, Toast.LENGTH_SHORT).show()
            } finally {
                appearanceBusy = false
            }
        }
    }
}
