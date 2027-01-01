package com.hulicode.feature.settings.presentation

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hulicode.core.net.GitHubMirrorMode
import com.hulicode.core.net.ProxyConfig
import com.hulicode.core.net.ProxyType
import com.hulicode.core.theme.ThemePackSlot
import com.hulicode.core.util.LogLevel
import com.hulicode.feature.agent.domain.mcp.McpScope
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.mcp.McpServerEntry
import com.hulicode.feature.agent.domain.mcp.McpServerStatus
import com.hulicode.feature.agent.domain.mcp.McpToolDescriptor
import com.hulicode.feature.agent.domain.permission.PermissionRule
import com.hulicode.feature.agent.domain.permission.PermissionScope
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.DashboardContext
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ModelTestResult
import com.hulicode.feature.agent.domain.provider.model.ProviderDashboardState
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.skill.SkillForm
import com.hulicode.feature.agent.domain.skill.SkillScope
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionForm
import com.hulicode.feature.agent.domain.subagent.AgentDefinitionScope
import com.hulicode.feature.agent.domain.subagent.SubagentModelTier
import com.hulicode.feature.agent.domain.subagent.SubagentTierSelection
import com.hulicode.feature.execution.domain.ConnectionState
import com.hulicode.feature.execution.domain.ContainerImageEntry
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.execution.domain.DownloadedImageRecord
import com.hulicode.feature.execution.domain.ExecutionBackend
import com.hulicode.feature.execution.domain.ExecutionMode
import com.hulicode.feature.plugin.domain.PluginTheme
import com.hulicode.feature.settings.data.repository.AppearanceConfiguration
import com.hulicode.feature.settings.data.repository.MirrorSpeedTestState
import com.hulicode.feature.settings.data.repository.UpdateChannel
import com.hulicode.feature.settings.domain.model.AppThemeMode
import com.hulicode.feature.settings.domain.model.DefaultSessionMode
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import com.hulicode.feature.settings.presentation.section.AppearanceSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.ContainerSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.GeneralSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.GitHubMirrorStateHolder
import com.hulicode.feature.settings.presentation.section.LogSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.McpSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.ModelSelectionStateHolder
import com.hulicode.feature.settings.presentation.section.PermissionSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.ProviderSettingsStateHolder
import com.hulicode.feature.settings.presentation.section.ProxySettingsStateHolder
import com.hulicode.feature.settings.presentation.section.SkillsAndSubAgentsStateHolder
import com.hulicode.feature.settings.presentation.section.TokenStatsStateHolder
import com.hulicode.feature.settings.presentation.section.UpdateCheckStateHolder
import com.hulicode.feature.settings.plugin.PluginSettingsContribution
import com.hulicode.feature.terminal.domain.model.TerminalSettings
import com.hulicode.feature.workspace.domain.model.RemoteConnection
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val generalHolder: GeneralSettingsStateHolder,
    private val appearanceHolder: AppearanceSettingsStateHolder,
    private val proxyHolder: ProxySettingsStateHolder,
    private val providerHolder: ProviderSettingsStateHolder,
    private val modelSelectionHolder: ModelSelectionStateHolder,
    private val logHolder: LogSettingsStateHolder,
    private val mcpHolder: McpSettingsStateHolder,
    private val skillsHolder: SkillsAndSubAgentsStateHolder,
    private val containerHolder: ContainerSettingsStateHolder,
    private val tokenStatsHolder: TokenStatsStateHolder,
    private val updateHolder: UpdateCheckStateHolder,
    private val githubMirrorHolder: GitHubMirrorStateHolder,
    private val permissionHolder: PermissionSettingsStateHolder,
    pluginSettings: PluginSettingsContribution
) : ViewModel() {
    val pluginSettings: PluginSettingsContribution = pluginSettings

    init {
        generalHolder.attach(viewModelScope)
        appearanceHolder.attach(viewModelScope)
        proxyHolder.attach(viewModelScope)
        providerHolder.attach(viewModelScope)
        modelSelectionHolder.attach(viewModelScope)
        logHolder.attach(viewModelScope)
        mcpHolder.attach(viewModelScope)
        skillsHolder.attach(viewModelScope)
        containerHolder.attach(viewModelScope)
        tokenStatsHolder.attach(viewModelScope)
        updateHolder.attach(viewModelScope)
        githubMirrorHolder.attach(viewModelScope)
        permissionHolder.attach(viewModelScope)
    }

    // ── 终端 / 外观 ──

    val terminalSettings: StateFlow<TerminalSettings> get() = appearanceHolder.terminalSettings
    fun setTerminalTheme(themeId: String) = appearanceHolder.setTerminalTheme(themeId)
    fun setTerminalFontSize(sizeSp: Int) = appearanceHolder.setTerminalFontSize(sizeSp)
    fun setTerminalCursorStyle(style: Int) = appearanceHolder.setTerminalCursorStyle(style)
    fun setTerminalFontPath(path: String) = appearanceHolder.setTerminalFontPath(path)
    fun setTerminalShowPluginTabs(enabled: Boolean) = appearanceHolder.setTerminalShowPluginTabs(enabled)

    val themeMode: StateFlow<AppThemeMode> get() = appearanceHolder.themeMode
    val themePresetId: StateFlow<String?> get() = appearanceHolder.themePresetId
    val dynamicColorEnabled: StateFlow<Boolean> get() = appearanceHolder.dynamicColorEnabled
    internal val appearance: StateFlow<AppearanceConfiguration> get() = appearanceHolder.appearance
    internal val availableThemePacks get() = appearanceHolder.availableThemePacks
    internal val themePacksLoaded get() = appearanceHolder.themePacksLoaded
    val backgroundImagePath: StateFlow<String?> get() = appearanceHolder.backgroundImagePath
    val backgroundAlpha: StateFlow<Float> get() = appearanceHolder.backgroundAlpha
    fun setThemeMode(mode: AppThemeMode) = appearanceHolder.setThemeMode(mode)
    fun setThemePreset(id: String) = appearanceHolder.setThemePreset(id)
    fun setDynamicColorEnabled(enabled: Boolean) = appearanceHolder.setDynamicColorEnabled(enabled)
    val fontSettings get() = appearanceHolder.fontSettings
    fun setFontMode(mode: com.hulicode.feature.settings.domain.model.FontMode) = appearanceHolder.setFontMode(mode)
    fun importFont(uri: Uri) = appearanceHolder.importFont(uri)
    fun clearCustomFont() = appearanceHolder.clearCustomFont()
    fun setFontScale(scale: Float) = appearanceHolder.setFontScale(scale)
    fun setLineHeightScale(scale: Float) = appearanceHolder.setLineHeightScale(scale)
    val navBarStyle get() = appearanceHolder.navBarStyle
    fun setNavBarStyle(style: com.hulicode.feature.settings.domain.model.NavBarStyle) =
        appearanceHolder.setNavBarStyle(style)
    internal fun loadThemePacks() = appearanceHolder.loadThemePacks()
    internal suspend fun applyThemePack(theme: PluginTheme, slots: Set<ThemePackSlot>): Boolean =
        appearanceHolder.applyThemePack(theme, slots)
    internal suspend fun selectAppearancePreset(id: String): Boolean =
        appearanceHolder.selectAppearancePreset(id)
    internal suspend fun selectDynamicAppearance(): Boolean = appearanceHolder.selectDynamicAppearance()
    internal suspend fun useBuiltInIcons(): Boolean = appearanceHolder.useBuiltInIcons()
    internal suspend fun selectTerminalAppearance(id: String): Boolean =
        appearanceHolder.selectTerminalAppearance(id)
    internal suspend fun useBuiltInEditorTheme(): Boolean = appearanceHolder.useBuiltInEditorTheme()
    internal suspend fun useDefaultPersonalization(): Boolean =
        appearanceHolder.useDefaultPersonalization()
    internal suspend fun selectAppearanceBackground(usePersonal: Boolean): Boolean =
        appearanceHolder.selectAppearanceBackground(usePersonal)
    internal suspend fun resetAppearanceSources(): Boolean = appearanceHolder.resetAppearanceSources()
    fun setBackgroundImage(uri: Uri) = appearanceHolder.setBackgroundImage(uri)
    fun clearBackgroundImage() = appearanceHolder.clearBackgroundImage()
    fun setBackgroundAlpha(alpha: Float) = appearanceHolder.setBackgroundAlpha(alpha)
    fun setCardAlpha(alpha: Float) = appearanceHolder.setCardAlpha(alpha)
    fun setBackgroundBlurDp(dp: Float) = appearanceHolder.setBackgroundBlurDp(dp)
    fun setNavBarAlpha(alpha: Float) = appearanceHolder.setNavBarAlpha(alpha)
    fun setCardCornerRadiusDp(dp: Float) = appearanceHolder.setCardCornerRadiusDp(dp)
    fun setCustomThemeColor(slot: String, hex: String) = appearanceHolder.setCustomThemeColor(slot, hex)
    fun setLiquidGlassGlobal(enabled: Boolean) = appearanceHolder.setLiquidGlassGlobal(enabled)
    fun setMiuiGlobal(enabled: Boolean) = appearanceHolder.setMiuiGlobal(enabled)
    fun setPopupMenuMaterial(material: com.hulicode.core.theme.PopupMenuMaterial) =
        appearanceHolder.setPopupMenuMaterial(material)

    // ── 全局代理 ──

    val proxyConfig: StateFlow<ProxyConfig> get() = proxyHolder.proxyConfig

    /** 代理连通性测试状态。 */
    sealed interface ProxyTestUiState {
        data object Idle : ProxyTestUiState
        data object Testing : ProxyTestUiState
        data class Success(val message: String) : ProxyTestUiState
        data class Error(val message: String) : ProxyTestUiState
    }

    val proxyTestState: StateFlow<ProxyTestUiState> get() = proxyHolder.proxyTestState
    fun setProxyEnabled(enabled: Boolean) = proxyHolder.setProxyEnabled(enabled)
    fun setProxyType(type: ProxyType) = proxyHolder.setProxyType(type)
    fun setProxyHost(host: String) = proxyHolder.setProxyHost(host)
    fun setProxyPort(port: Int) = proxyHolder.setProxyPort(port)
    fun setProxyUsername(username: String) = proxyHolder.setProxyUsername(username)
    fun setProxyPassword(password: String) = proxyHolder.setProxyPassword(password)
    fun setProxyNoProxy(noProxy: String) = proxyHolder.setProxyNoProxy(noProxy)
    fun setProxyDirectFallback(allowed: Boolean) =
        proxyHolder.setProxyDirectFallback(allowed)
    fun setProxyGitOAuthDirectFallback(allowed: Boolean) =
        proxyHolder.setProxyGitOAuthDirectFallback(allowed)
    fun testProxy(probeUrl: String) = proxyHolder.testProxy(probeUrl)
    fun testProxy(cfg: ProxyConfig, probeUrl: String) = proxyHolder.testProxy(cfg, probeUrl)

    // ── 提供商与模型 ──

    val providers: StateFlow<List<AIProviderConfig>> get() = providerHolder.providers
    val fetchState: StateFlow<FetchState> get() = providerHolder.fetchState
    val testResults: StateFlow<Map<String, ModelTestResult>> get() = providerHolder.testResults
    val modelMetadata: StateFlow<Map<String, ModelMetadata>> get() = providerHolder.modelMetadata
    val testing: StateFlow<Set<String>> get() = providerHolder.testing
    val dashboardTestState: StateFlow<ProviderDashboardState> get() = providerHolder.dashboardTestState
    val dashboardScripts: StateFlow<List<String>> get() = providerHolder.dashboardScripts
    val providerDashboards: StateFlow<Map<String, ProviderDashboardState>> get() = providerHolder.providerDashboards
    fun setProviderEnabled(id: String, isEnabled: Boolean) = providerHolder.setProviderEnabled(id, isEnabled)
    fun setProvidersEnabled(ids: Collection<String>, isEnabled: Boolean) =
        providerHolder.setProvidersEnabled(ids, isEnabled)
    fun saveProvider(provider: AIProviderConfig) = providerHolder.saveProvider(provider)
    fun deleteProvider(id: String) = providerHolder.deleteProvider(id)
    fun deleteProviders(ids: Collection<String>) = providerHolder.deleteProviders(ids)
    fun reorderProviders(fromIndex: Int, toIndex: Int) = providerHolder.reorderProviders(fromIndex, toIndex)
    fun fetchModels(provider: AIProviderConfig) = providerHolder.fetchModels(provider)
    suspend fun resolveAutoModelMetadata(
        type: ProviderType,
        modelId: String,
        providerId: String? = null,
        provider: com.hulicode.feature.agent.domain.provider.model.AIProviderConfig? = null
    ): ModelMetadata =
        providerHolder.resolveAutoModelMetadata(type, modelId, providerId, provider)
    fun resolveModelMetadata(providerId: String, type: ProviderType, modelIds: List<String>) =
        providerHolder.resolveModelMetadata(providerId, type, modelIds)
    fun loadAllModelMetadata() = providerHolder.loadAllModelMetadata()
    fun resetFetchState() = providerHolder.resetFetchState()
    fun testModel(provider: AIProviderConfig, model: String) = providerHolder.testModel(provider, model)
    suspend fun runModelTest(provider: AIProviderConfig, model: String): ModelTestResult =
        providerHolder.runModelTest(provider, model)
    fun clearTestResults() = providerHolder.clearTestResults()
    fun loadDashboardScripts() = providerHolder.loadDashboardScripts()
    fun testDashboardScript(provider: AIProviderConfig, scriptPath: String) =
        providerHolder.testDashboardScript(provider, scriptPath)
    fun clearDashboardTestState() = providerHolder.clearDashboardTestState()
    fun refreshProviderDashboard(
        provider: AIProviderConfig,
        context: DashboardContext? = null,
        force: Boolean = false
    ) = providerHolder.refreshProviderDashboard(provider, context, force)
    fun selectModel(providerId: String, model: String) = providerHolder.selectModel(providerId, model)

    val defaultModelProviderId: StateFlow<String> get() = modelSelectionHolder.defaultModelProviderId
    val defaultModel: StateFlow<String> get() = modelSelectionHolder.defaultModel
    val visionProviderId: StateFlow<String> get() = modelSelectionHolder.visionProviderId
    val visionModel: StateFlow<String> get() = modelSelectionHolder.visionModel
    val compactionProviderId: StateFlow<String> get() = modelSelectionHolder.compactionProviderId
    val compactionModel: StateFlow<String> get() = modelSelectionHolder.compactionModel
    val titleProviderId: StateFlow<String> get() = modelSelectionHolder.titleProviderId
    val titleModel: StateFlow<String> get() = modelSelectionHolder.titleModel
    val subagentTierSelections: StateFlow<Map<SubagentModelTier, SubagentTierSelection>> get() = modelSelectionHolder.subagentTierSelections
    val imageGenProviderId: StateFlow<String> get() = modelSelectionHolder.imageGenProviderId
    val imageGenModel: StateFlow<String> get() = modelSelectionHolder.imageGenModel
    fun setVisionModel(providerId: String, model: String) = modelSelectionHolder.setVisionModel(providerId, model)
    fun clearVisionModel() = modelSelectionHolder.clearVisionModel()
    fun setCompactionModel(providerId: String, model: String) = modelSelectionHolder.setCompactionModel(providerId, model)
    fun clearCompactionModel() = modelSelectionHolder.clearCompactionModel()
    fun setTitleModel(providerId: String, model: String) = modelSelectionHolder.setTitleModel(providerId, model)
    fun clearTitleModel() = modelSelectionHolder.clearTitleModel()
    fun setSubagentTierModel(tier: SubagentModelTier, providerId: String, model: String) =
        modelSelectionHolder.setSubagentTierModel(tier, providerId, model)
    fun clearSubagentTier(tier: SubagentModelTier) = modelSelectionHolder.clearSubagentTier(tier)
    fun setImageGenModel(providerId: String, model: String) = modelSelectionHolder.setImageGenModel(providerId, model)
    fun clearImageGenModel() = modelSelectionHolder.clearImageGenModel()

    // ── 通用设置 ──

    val keepaliveEnabled: StateFlow<Boolean> get() = generalHolder.keepaliveEnabled
    val screenOnEnabled: StateFlow<Boolean> get() = generalHolder.screenOnEnabled
    val screenCaptureBlocked: StateFlow<Boolean> get() = generalHolder.screenCaptureBlocked
    val agentSoundEnabled: StateFlow<Boolean> get() = generalHolder.agentSoundEnabled
    val liveNotificationEnabled: StateFlow<Boolean> get() = generalHolder.liveNotificationEnabled
    val approvalNotificationEnabled: StateFlow<Boolean> get() = generalHolder.approvalNotificationEnabled
    val autoRemoveStaleModels: StateFlow<Boolean> get() = generalHolder.autoRemoveStaleModels
    val startupSessionMode: StateFlow<StartupSessionMode> get() = generalHolder.startupSessionMode
    val defaultSessionMode: StateFlow<DefaultSessionMode> get() = generalHolder.defaultSessionMode
    val firstByteTimeoutSec: StateFlow<Int> get() = generalHolder.firstByteTimeoutSec
    val streamIdleTimeoutSec: StateFlow<Int> get() = generalHolder.streamIdleTimeoutSec
    val maxNetworkRetries: StateFlow<Int> get() = generalHolder.maxNetworkRetries
    val retryBaseDelaySec: StateFlow<Int> get() = generalHolder.retryBaseDelaySec
    val retryMaxDelaySec: StateFlow<Int> get() = generalHolder.retryMaxDelaySec
    val sftpChannelLimit: StateFlow<Int> get() = generalHolder.sftpChannelLimit
    val sandboxKeepaliveEnabled: StateFlow<Boolean> get() = generalHolder.sandboxKeepaliveEnabled
    val subagentMaxRunning: StateFlow<Int> get() = generalHolder.subagentMaxRunning
    val enterToSend: StateFlow<Boolean> get() = generalHolder.enterToSend
    val superIslandEnabled: StateFlow<Boolean> get() = generalHolder.superIslandEnabled
    val floatingWindowSettings: StateFlow<com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings>
        get() = generalHolder.floatingWindowSettings
    val runMessageDeliveryMode: StateFlow<com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode> get() = generalHolder.runMessageDeliveryMode
    val autoExpandReasoning: StateFlow<Boolean> get() = generalHolder.autoExpandReasoning
    val autoCollapseReasoningDone: StateFlow<Boolean> get() = generalHolder.autoCollapseReasoningDone
    val sidebarSessionGroupExpansion: StateFlow<Set<SidebarSessionGroupPreference>> get() = generalHolder.sidebarSessionGroupExpansion
    val compactionThresholdPercent: StateFlow<Int> get() = generalHolder.compactionThresholdPercent
    val compactionMemoryEnabled: StateFlow<Boolean> get() = generalHolder.compactionMemoryEnabled
    val sendFileMaxSizeMb: StateFlow<Int> get() = generalHolder.sendFileMaxSizeMb
    val goalMaxTurns: StateFlow<Int> get() = generalHolder.goalMaxTurns
    val goalMaxTokens: StateFlow<Int> get() = generalHolder.goalMaxTokens
    val goalProMode: StateFlow<Boolean> get() = generalHolder.goalProMode
    val reasoningMaxDurationSec: StateFlow<Int> get() = generalHolder.reasoningMaxDurationSec
    val reasoningMaxTokens: StateFlow<Int> get() = generalHolder.reasoningMaxTokens
    val toolLoopRepeatLimit: StateFlow<Int> get() = generalHolder.toolLoopRepeatLimit
    val loopDetectionEnabled: StateFlow<Boolean> get() = generalHolder.loopDetectionEnabled
    val loopDetectionMode: StateFlow<com.hulicode.feature.agent.domain.preferences.LoopDetectionMode> get() = generalHolder.loopDetectionMode
    val loopJudgeProviderId: StateFlow<String> get() = generalHolder.loopJudgeProviderId
    val loopJudgeModel: StateFlow<String> get() = generalHolder.loopJudgeModel
    val deleteExternalWorkspaceSessions: StateFlow<Boolean> get() = generalHolder.deleteExternalWorkspaceSessions
    val languageTag: StateFlow<String?> get() = generalHolder.languageTag
    val promptsAnnouncementText: StateFlow<String> get() = generalHolder.promptsAnnouncementText
    val promptsAnnouncementOutdated: StateFlow<Boolean> get() = generalHolder.promptsAnnouncementOutdated
    fun setKeepaliveEnabled(enabled: Boolean) = generalHolder.setKeepaliveEnabled(enabled)
    fun setScreenOnEnabled(enabled: Boolean) = generalHolder.setScreenOnEnabled(enabled)
    fun setScreenCaptureBlocked(blocked: Boolean) = generalHolder.setScreenCaptureBlocked(blocked)
    fun setAgentSoundEnabled(enabled: Boolean) = generalHolder.setAgentSoundEnabled(enabled)
    fun setLiveNotificationEnabled(enabled: Boolean) = generalHolder.setLiveNotificationEnabled(enabled)
    fun setApprovalNotificationEnabled(enabled: Boolean) = generalHolder.setApprovalNotificationEnabled(enabled)
    fun setAutoRemoveStaleModels(enabled: Boolean) = generalHolder.setAutoRemoveStaleModels(enabled)
    fun setStartupSessionMode(mode: StartupSessionMode) = generalHolder.setStartupSessionMode(mode)
    fun setDefaultSessionMode(mode: DefaultSessionMode) = generalHolder.setDefaultSessionMode(mode)
    fun setFirstByteTimeoutSec(sec: Int) = generalHolder.setFirstByteTimeoutSec(sec)
    fun setStreamIdleTimeoutSec(sec: Int) = generalHolder.setStreamIdleTimeoutSec(sec)
    fun setMaxNetworkRetries(count: Int) = generalHolder.setMaxNetworkRetries(count)
    fun setRetryBaseDelaySec(sec: Int) = generalHolder.setRetryBaseDelaySec(sec)
    fun setRetryMaxDelaySec(sec: Int) = generalHolder.setRetryMaxDelaySec(sec)
    fun setSftpChannelLimit(limit: Int) = generalHolder.setSftpChannelLimit(limit)
    fun setSandboxKeepaliveEnabled(enabled: Boolean) = generalHolder.setSandboxKeepaliveEnabled(enabled)
    fun setSubagentMaxRunning(limit: Int) = generalHolder.setSubagentMaxRunning(limit)
    fun setEnterToSend(enabled: Boolean) = generalHolder.setEnterToSend(enabled)
    fun setSuperIslandEnabled(enabled: Boolean) = generalHolder.setSuperIslandEnabled(enabled)
    fun setFloatingWindowEnabled(enabled: Boolean) = generalHolder.setFloatingWindowEnabled(enabled)
    fun setFloatingWindowSizeDp(sizeDp: Int) = generalHolder.setFloatingWindowSizeDp(sizeDp)
    fun setFloatingWindowOpacityPercent(percent: Int) = generalHolder.setFloatingWindowOpacityPercent(percent)
    fun setFloatingWindowOnlyInBackground(only: Boolean) = generalHolder.setFloatingWindowOnlyInBackground(only)
    fun setFloatingWindowEdgeDock(enabled: Boolean) = generalHolder.setFloatingWindowEdgeDock(enabled)
    fun setFloatingWindowShowText(show: Boolean) = generalHolder.setFloatingWindowShowText(show)
    fun setFloatingWindowShowStatusDot(show: Boolean) = generalHolder.setFloatingWindowShowStatusDot(show)
    fun setFloatingWindowShowContextInfo(show: Boolean) = generalHolder.setFloatingWindowShowContextInfo(show)
    fun setFloatingWindowShowSshInfo(show: Boolean) = generalHolder.setFloatingWindowShowSshInfo(show)
    fun setFloatingWindowShowRemoteStatsInfo(show: Boolean) = generalHolder.setFloatingWindowShowRemoteStatsInfo(show)
    fun setRunMessageDeliveryMode(mode: com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode) =
        generalHolder.setRunMessageDeliveryMode(mode)
    fun setAutoExpandReasoning(enabled: Boolean) = generalHolder.setAutoExpandReasoning(enabled)
    fun setAutoCollapseReasoningDone(enabled: Boolean) = generalHolder.setAutoCollapseReasoningDone(enabled)
    fun setSidebarSessionGroupExpanded(group: SidebarSessionGroupPreference, expanded: Boolean) =
        generalHolder.setSidebarSessionGroupExpanded(group, expanded)
    fun setCompactionThresholdPercent(percent: Int) = generalHolder.setCompactionThresholdPercent(percent)
    fun setCompactionMemoryEnabled(enabled: Boolean) = generalHolder.setCompactionMemoryEnabled(enabled)
    fun setSendFileMaxSizeMb(mb: Int) = generalHolder.setSendFileMaxSizeMb(mb)
    fun setGoalMaxTurns(turns: Int) = generalHolder.setGoalMaxTurns(turns)
    fun setGoalMaxTokens(tokens: Int) = generalHolder.setGoalMaxTokens(tokens)
    fun setGoalProMode(enabled: Boolean) = generalHolder.setGoalProMode(enabled)
    fun setReasoningMaxDurationSec(sec: Int) = generalHolder.setReasoningMaxDurationSec(sec)
    fun setReasoningMaxTokens(tokens: Int) = generalHolder.setReasoningMaxTokens(tokens)
    fun setToolLoopRepeatLimit(limit: Int) = generalHolder.setToolLoopRepeatLimit(limit)
    fun setLoopDetectionEnabled(enabled: Boolean) = generalHolder.setLoopDetectionEnabled(enabled)
    fun setLoopDetectionMode(mode: com.hulicode.feature.agent.domain.preferences.LoopDetectionMode) =
        generalHolder.setLoopDetectionMode(mode)
    fun setLoopJudgeModel(providerId: String, model: String) = generalHolder.setLoopJudgeModel(providerId, model)
    fun clearLoopJudgeModel() = generalHolder.clearLoopJudgeModel()
    fun setDeleteExternalWorkspaceSessions(enabled: Boolean) =
        generalHolder.setDeleteExternalWorkspaceSessions(enabled)
    fun setLanguage(tag: String?) = generalHolder.setLanguage(tag)
    fun markPromptsAnnouncementShown() = generalHolder.markPromptsAnnouncementShown()

    // ── 日志 ──

    val logLevel: StateFlow<LogLevel> get() = logHolder.logLevel
    internal val logViewer: SettingsLogViewer get() = logHolder.logViewer
    fun setLogLevel(level: LogLevel) = logHolder.setLogLevel(level)

    // ── MCP ──

    val mcpEntries: StateFlow<List<McpServerEntry>> get() = mcpHolder.mcpEntries
    val mcpStatuses: StateFlow<List<McpServerStatus>> get() = mcpHolder.mcpStatuses
    val mcpReloading: StateFlow<Boolean> get() = mcpHolder.mcpReloading
    val mcpAuthState: StateFlow<McpAuthUiState> get() = mcpHolder.mcpAuthState
    val mcpImportState: StateFlow<McpImportUiState> get() = mcpHolder.mcpImportState
    fun upsertMcpServer(originalName: String?, initialScope: McpScope?, config: McpServerConfig, scope: McpScope) =
        mcpHolder.upsertMcpServer(originalName, initialScope, config, scope)
    fun saveAndAuthorizeMcpServer(
        originalName: String?,
        initialScope: McpScope?,
        config: McpServerConfig,
        scope: McpScope
    ) = mcpHolder.saveAndAuthorizeMcpServer(originalName, initialScope, config, scope)
    fun deleteMcpServer(name: String, scope: McpScope) = mcpHolder.deleteMcpServer(name, scope)
    fun deleteMcpServers(targets: List<Pair<String, McpScope>>) = mcpHolder.deleteMcpServers(targets)
    fun setMcpServersEnabled(targets: List<Pair<String, McpScope>>, enabled: Boolean) =
        mcpHolder.setMcpServersEnabled(targets, enabled)
    fun reconnectMcpServers(names: Collection<String>) = mcpHolder.reconnectMcpServers(names)
    fun setMcpServerEnabled(name: String, enabled: Boolean, scope: McpScope) =
        mcpHolder.setMcpServerEnabled(name, enabled, scope)
    fun authorizeMcpServer(name: String) = mcpHolder.authorizeMcpServer(name)
    fun cancelMcpAuthorize(name: String) = mcpHolder.cancelMcpAuthorize(name)
    fun importMcpServersFromJson(raw: String, scope: McpScope) = mcpHolder.importMcpServersFromJson(raw, scope)
    fun clearMcpImportState() = mcpHolder.clearMcpImportState()
    fun logoutMcpServer(name: String) = mcpHolder.logoutMcpServer(name)
    fun clearMcpAuthState() = mcpHolder.clearMcpAuthState()
    fun reloadMcp() = mcpHolder.reloadMcp()
    fun reloadMcpServer(name: String) = mcpHolder.reloadMcpServer(name)
    fun trustMcpServer(name: String, fingerprint: String? = null) = mcpHolder.trustMcpServer(name, fingerprint)
    fun getMcpServerTools(serverName: String?): List<McpToolDescriptor> = mcpHolder.getMcpServerTools(serverName)

    // ── 技能与子代理 ──

    val skills: StateFlow<List<SkillUiEntry>> get() = skillsHolder.skills
    val skillSaveState: StateFlow<SkillSaveState> get() = skillsHolder.skillSaveState
    val skillImportState: StateFlow<SkillImportState> get() = skillsHolder.skillImportState
    val skillDeleting: StateFlow<Set<String>> get() = skillsHolder.skillDeleting
    val subAgents: StateFlow<List<SubAgentUiEntry>> get() = skillsHolder.subAgents
    val subAgentSaveState: StateFlow<SubAgentSaveState> get() = skillsHolder.subAgentSaveState
    val subAgentDeleting: StateFlow<Set<String>> get() = skillsHolder.subAgentDeleting
    fun refreshSkills() = skillsHolder.refreshSkills()
    fun setSkillEnabled(name: String, enabled: Boolean, scope: SkillScope) =
        skillsHolder.setSkillEnabled(name, enabled, scope)
    fun setSkillsEnabled(targets: List<Pair<String, SkillScope>>, enabled: Boolean) =
        skillsHolder.setSkillsEnabled(targets, enabled)
    fun deleteSkill(name: String, scope: SkillScope) = skillsHolder.deleteSkill(name, scope)
    fun deleteSkills(targets: List<Pair<String, SkillScope>>) = skillsHolder.deleteSkills(targets)
    fun saveSkill(form: SkillForm, scope: SkillScope, originalName: String? = null) =
        skillsHolder.saveSkill(form, scope, originalName)
    fun clearSkillSaveState() = skillsHolder.clearSkillSaveState()
    fun importSkillFromMarkdown(uri: Uri, scope: SkillScope) = skillsHolder.importSkillFromMarkdown(uri, scope)
    fun importSkillsFromZip(uri: Uri, scope: SkillScope) = skillsHolder.importSkillsFromZip(uri, scope)
    fun clearSkillImportState() = skillsHolder.clearSkillImportState()
    fun refreshSubAgents() = skillsHolder.refreshSubAgents()
    fun setSubAgentEnabled(name: String, enabled: Boolean, scope: AgentDefinitionScope) =
        skillsHolder.setSubAgentEnabled(name, enabled, scope)
    fun setSubAgentsEnabled(targets: List<Pair<String, AgentDefinitionScope>>, enabled: Boolean) =
        skillsHolder.setSubAgentsEnabled(targets, enabled)
    fun saveSubAgent(
        form: AgentDefinitionForm,
        scope: AgentDefinitionScope,
        originalName: String? = null
    ) = skillsHolder.saveSubAgent(form, scope, originalName)
    fun clearSubAgentSaveState() = skillsHolder.clearSubAgentSaveState()
    fun availableToolNames(): List<String> = skillsHolder.availableToolNames()
    fun deleteSubAgent(name: String, scope: AgentDefinitionScope) = skillsHolder.deleteSubAgent(name, scope)
    fun deleteSubAgents(targets: List<Pair<String, AgentDefinitionScope>>) = skillsHolder.deleteSubAgents(targets)

    // ── 权限规则 ──

    val globalRules: StateFlow<List<PermissionRule>> get() = permissionHolder.globalRules
    val projectRules: StateFlow<List<PermissionRule>> get() = permissionHolder.projectRules
    val projectRulesTrusted: StateFlow<Boolean> get() = permissionHolder.projectRulesTrusted
    fun trustProjectRules() = permissionHolder.trustProjectRules()
    val currentProjectName: StateFlow<String?> get() = permissionHolder.currentProjectName
    val disableSafetyInterception: StateFlow<Boolean> get() = permissionHolder.disableSafetyInterception
    fun deleteGlobalRule(rule: PermissionRule) = permissionHolder.deleteGlobalRule(rule)
    fun deleteProjectRule(rule: PermissionRule) = permissionHolder.deleteProjectRule(rule)
    fun promoteRuleToGlobal(rule: PermissionRule) = permissionHolder.promoteRuleToGlobal(rule)
    fun setDisableSafetyInterception(disabled: Boolean) = permissionHolder.setDisableSafetyInterception(disabled)

    // ── 工具开关（整工具禁止规则，禁止即不下发给模型） ──

    fun toggleableToolNames(): List<String> = permissionHolder.toggleableToolNames()
    fun toggleableTools(): List<Pair<String, String>> = permissionHolder.toggleableTools()
    fun setToolEnabled(toolName: String, enabled: Boolean) = permissionHolder.setToolEnabled(toolName, enabled)
    fun denyTool(scope: PermissionScope, toolName: String) = permissionHolder.denyTool(scope, toolName)

    // ── 容器与执行后端 ──

    val activeProfileId: StateFlow<String> get() = containerHolder.activeProfileId
    val defaultContainerId: StateFlow<String> get() = containerHolder.defaultContainerId
    val customProfiles: StateFlow<List<ContainerProfile>> get() = containerHolder.customProfiles
    val profiles: StateFlow<List<ContainerProfile>> get() = containerHolder.profiles
    val containerOsMap: StateFlow<Map<String, String>> get() = containerHolder.containerOsMap
    val containerAnnouncementText: StateFlow<String> get() = containerHolder.containerAnnouncementText
    val containerAnnouncementOutdated: StateFlow<Boolean> get() = containerHolder.containerAnnouncementOutdated
    val imageCatalog: StateFlow<List<ContainerImageEntry>> get() = containerHolder.imageCatalog
    val imageSourceOptions: StateFlow<List<String>> get() = containerHolder.imageSourceOptions
    val selectedImageSource: StateFlow<String> get() = containerHolder.selectedImageSource
    val downloadedImages: StateFlow<Map<String, DownloadedImageRecord>> get() = containerHolder.downloadedImages
    val downloadedIdsWithFile: StateFlow<Set<String>> get() = containerHolder.downloadedIdsWithFile
    val imageImporting: StateFlow<Boolean> get() = containerHolder.imageImporting
    val sourceUnavailableIds: StateFlow<Set<String>> get() = containerHolder.sourceUnavailableIds
    val imageVersions: StateFlow<Map<String, String>> get() = containerHolder.imageVersions
    val containerImageDownload: StateFlow<ContainerImageDownloadUiState> get() = containerHolder.containerImageDownload
    val containerReset: StateFlow<ContainerResetUiState?> get() = containerHolder.containerReset
    val executionMode: StateFlow<ExecutionMode> get() = containerHolder.executionMode
    val activeBackend: StateFlow<ExecutionBackend> get() = containerHolder.activeBackend
    val activeBackendId: StateFlow<String> get() = containerHolder.activeBackendId
    val pluginExecutionBackends: StateFlow<List<ExecutionBackend>> get() = containerHolder.pluginExecutionBackends
    val connectionState: StateFlow<ConnectionState> get() = containerHolder.connectionState
    val sshConnectError: StateFlow<String?> get() = containerHolder.sshConnectError
    val instaBoxStatus get() = containerHolder.instaBoxStatus

    /** 当前激活本地容器是否已安装就绪（IO 线程调用，见 ContainerSettingsStateHolder）。 */
    fun isActiveContainerInstalled(): Boolean = containerHolder.isActiveContainerInstalled()

    fun activeContainerRootfsPath(): String = containerHolder.activeContainerRootfsPath()
    val remoteConnections: StateFlow<List<RemoteConnection>> get() = containerHolder.remoteConnections
    fun reconnectSsh() = containerHolder.reconnectSsh()
    fun setActiveContainerProfile(id: String) = containerHolder.setActiveContainerProfile(id)
    fun setDefaultContainerId(id: String) = containerHolder.setDefaultContainerId(id)
    fun setActiveExecutionBackend(id: String) = containerHolder.setActiveExecutionBackend(id)
    fun resetContainer(profile: ContainerProfile) = containerHolder.resetContainer(profile)
    fun restoreBuiltinAlpine() = containerHolder.restoreBuiltinAlpine()
    fun saveCustomContainerProfile(profile: ContainerProfile) = containerHolder.saveCustomContainerProfile(profile)
    fun reorderContainerProfiles(fromIndex: Int, toIndex: Int) =
        containerHolder.reorderContainerProfiles(fromIndex, toIndex)
    fun editCustomContainerProfile(profile: ContainerProfile) = containerHolder.editCustomContainerProfile(profile)
    fun deleteContainerProfile(profile: ContainerProfile) = containerHolder.deleteContainerProfile(profile)
    fun markContainerAnnouncementShown() = containerHolder.markContainerAnnouncementShown()
    fun setImageSource(sourceId: String) = containerHolder.setImageSource(sourceId)
    fun sourceDisplayName(sourceId: String, languageTag: String?): String =
        containerHolder.sourceDisplayName(sourceId, languageTag)
    fun startContainerImageDownload(entry: ContainerImageEntry, sourceId: String) =
        containerHolder.startContainerImageDownload(entry, sourceId)
    fun cancelContainerImageDownload() = containerHolder.cancelContainerImageDownload()
    fun importDownloadedImage(entryId: String, fileUri: String) =
        containerHolder.importDownloadedImage(entryId, fileUri)
    fun deleteDownloadedImage(entryId: String) = containerHolder.deleteDownloadedImage(entryId)
    fun deleteDownloadedImages(entryIds: Set<String>) = containerHolder.deleteDownloadedImages(entryIds)

    // ── Token 统计 ──

    val tokenStatsPeriod: StateFlow<TokenStatsPeriod> get() = tokenStatsHolder.tokenStatsPeriod
    val tokenStats: StateFlow<TokenStatsUiState> get() = tokenStatsHolder.tokenStats
    val filterProviderId: StateFlow<String?> get() = tokenStatsHolder.filterProviderId
    val filterModel: StateFlow<String?> get() = tokenStatsHolder.filterModel
    fun setTokenStatsPeriod(period: TokenStatsPeriod) = tokenStatsHolder.setTokenStatsPeriod(period)
    fun setFilterProviderId(providerId: String?) = tokenStatsHolder.setFilterProviderId(providerId)
    fun setFilterModel(model: String?) = tokenStatsHolder.setFilterModel(model)
    fun clearTokenStatsFilters() = tokenStatsHolder.clearTokenStatsFilters()
    fun setFilterCallKind(kind: String?) = tokenStatsHolder.setFilterCallKind(kind)
    fun setFilterCallStatus(status: String?) = tokenStatsHolder.setFilterCallStatus(status)
    fun setTokenStatsPage(page: Int) = tokenStatsHolder.setTokenStatsPage(page)
    fun setProviderStatsPage(page: Int) = tokenStatsHolder.setProviderStatsPage(page)
    fun setModelStatsPage(page: Int) = tokenStatsHolder.setModelStatsPage(page)
    fun resetTokenStats() = tokenStatsHolder.resetTokenStats()

    // ── 检查更新 ──

    val updateCheckState: StateFlow<UpdateCheckUiState> get() = updateHolder.updateCheckState
    val updateCheckVisible: StateFlow<Boolean> get() = updateHolder.updateCheckVisible
    val updateCheckEnabled: StateFlow<Boolean> get() = updateHolder.updateCheckEnabled
    val updateCheckChannel: StateFlow<UpdateChannel> get() = updateHolder.updateCheckChannel
    val inAppInstallSupported: Boolean get() = updateHolder.inAppInstallSupported
    fun checkUpdate(manual: Boolean) = updateHolder.checkUpdate(manual)
    fun downloadAndInstall() = updateHolder.downloadAndInstall()
    fun dismissUpdateCheck() = updateHolder.dismissUpdateCheck()
    fun setUpdateCheckEnabled(enabled: Boolean) = updateHolder.setUpdateCheckEnabled(enabled)
    fun setUpdateCheckChannel(channel: UpdateChannel) = updateHolder.setUpdateCheckChannel(channel)

    // ── GitHub 加速镜像 ──

    val githubMirror: StateFlow<String> get() = githubMirrorHolder.mirror
    val githubMirrorMode: StateFlow<GitHubMirrorMode> get() = githubMirrorHolder.mode
    val githubMirrorSpeedTest: StateFlow<MirrorSpeedTestState> get() = githubMirrorHolder.speedTestState
    fun setGitHubMirror(value: String) = githubMirrorHolder.setMirror(value)
    fun setGitHubMirrorAuto() = githubMirrorHolder.setAutoMode()
    fun setGitHubMirrorCustom(value: String) = githubMirrorHolder.setCustomMirror(value)
    fun setGitHubMirrorDirect() = githubMirrorHolder.setDirect()
    fun setGitHubMirrorProxy() = githubMirrorHolder.setProxy()
    fun retestGitHubMirror() = githubMirrorHolder.retest()
}
