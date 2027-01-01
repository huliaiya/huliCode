package com.hulicode.feature.settings.presentation.section

import android.content.Context
import com.hulicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.hulicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.hulicode.feature.execution.domain.DEFAULT_SANDBOX_KEEPALIVE_ENABLED
import com.hulicode.feature.execution.domain.DEFAULT_SFTP_CHANNEL_LIMIT
import com.hulicode.feature.settings.data.repository.DEFAULT_RETRY_BASE_DELAY_SEC
import com.hulicode.feature.settings.data.repository.DEFAULT_RETRY_MAX_DELAY_SEC
import com.hulicode.feature.settings.data.repository.DEFAULT_SUBAGENT_MAX_RUNNING
import com.hulicode.feature.settings.data.repository.GeneralSettingsRepository
import com.hulicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.hulicode.feature.settings.data.repository.LanguageSettingsRepository
import com.hulicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.ReasoningLoopSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenCaptureSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.hulicode.feature.settings.domain.model.DefaultSessionMode
import com.hulicode.feature.agent.domain.preferences.LoopDetectionMode
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopDefaults
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

@ViewModelScoped
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class GeneralSettingsStateHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val keepaliveSettingsRepository: KeepaliveSettingsRepository,
    private val screenOnSettingsRepository: ScreenOnSettingsRepository,
    private val screenCaptureSettingsRepository: ScreenCaptureSettingsRepository,
    private val agentSoundSettingsRepository: AgentSoundSettingsRepository,
    private val liveNotificationSettingsRepository: LiveNotificationSettingsRepository,
    private val approvalNotificationSettingsRepository: ApprovalNotificationSettingsRepository,
    private val languageSettingsRepository: LanguageSettingsRepository,
    private val reasoningLoopSettingsRepository: ReasoningLoopSettingsRepository
) : SectionStateHolder() {
    private val _keepaliveEnabled = MutableStateFlow(false)
    val keepaliveEnabled: StateFlow<Boolean> = _keepaliveEnabled.asStateFlow()

    private val _screenOnEnabled = MutableStateFlow(false)
    val screenOnEnabled: StateFlow<Boolean> = _screenOnEnabled.asStateFlow()

    // 禁止截屏录屏默认开启：初值 true，避免设置页先闪一下关闭态。
    private val _screenCaptureBlocked = MutableStateFlow(true)
    val screenCaptureBlocked: StateFlow<Boolean> = _screenCaptureBlocked.asStateFlow()

    private val _agentSoundEnabled = MutableStateFlow(false)
    val agentSoundEnabled: StateFlow<Boolean> = _agentSoundEnabled.asStateFlow()

    private val _liveNotificationEnabled = MutableStateFlow(false)
    val liveNotificationEnabled: StateFlow<Boolean> = _liveNotificationEnabled.asStateFlow()

    private val _approvalNotificationEnabled = MutableStateFlow(false)
    val approvalNotificationEnabled: StateFlow<Boolean> = _approvalNotificationEnabled.asStateFlow()

    private val _autoRemoveStaleModels = MutableStateFlow(true)
    val autoRemoveStaleModels: StateFlow<Boolean> = _autoRemoveStaleModels.asStateFlow()

    private val _startupSessionMode = MutableStateFlow(StartupSessionMode.NEW_SESSION)
    val startupSessionMode: StateFlow<StartupSessionMode> = _startupSessionMode.asStateFlow()

    private val _defaultSessionMode = MutableStateFlow(DefaultSessionMode.BUILD)
    val defaultSessionMode: StateFlow<DefaultSessionMode> = _defaultSessionMode.asStateFlow()

    private val _firstByteTimeoutSec = MutableStateFlow(300)
    val firstByteTimeoutSec: StateFlow<Int> = _firstByteTimeoutSec.asStateFlow()

    private val _streamIdleTimeoutSec = MutableStateFlow(300)
    val streamIdleTimeoutSec: StateFlow<Int> = _streamIdleTimeoutSec.asStateFlow()

    private val _maxNetworkRetries = MutableStateFlow(6)
    val maxNetworkRetries: StateFlow<Int> = _maxNetworkRetries.asStateFlow()

    private val _retryBaseDelaySec = MutableStateFlow(DEFAULT_RETRY_BASE_DELAY_SEC)
    val retryBaseDelaySec: StateFlow<Int> = _retryBaseDelaySec.asStateFlow()

    private val _retryMaxDelaySec = MutableStateFlow(DEFAULT_RETRY_MAX_DELAY_SEC)
    val retryMaxDelaySec: StateFlow<Int> = _retryMaxDelaySec.asStateFlow()

    private val _sftpChannelLimit = MutableStateFlow(DEFAULT_SFTP_CHANNEL_LIMIT)
    val sftpChannelLimit: StateFlow<Int> = _sftpChannelLimit.asStateFlow()

    private val _sandboxKeepaliveEnabled = MutableStateFlow(DEFAULT_SANDBOX_KEEPALIVE_ENABLED)
    val sandboxKeepaliveEnabled: StateFlow<Boolean> = _sandboxKeepaliveEnabled.asStateFlow()

    private val _subagentMaxRunning = MutableStateFlow(DEFAULT_SUBAGENT_MAX_RUNNING)
    val subagentMaxRunning: StateFlow<Int> = _subagentMaxRunning.asStateFlow()

    private val _enterToSend = MutableStateFlow(false)
    val enterToSend: StateFlow<Boolean> = _enterToSend.asStateFlow()

    private val _superIslandEnabled = MutableStateFlow(true)
    val superIslandEnabled: StateFlow<Boolean> = _superIslandEnabled.asStateFlow()

    private val _floatingWindowSettings =
        MutableStateFlow(com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings())
    val floatingWindowSettings: StateFlow<com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings> =
        _floatingWindowSettings.asStateFlow()

    private val _runMessageDeliveryMode = MutableStateFlow(RunMessageDeliveryMode.QUEUE)
    val runMessageDeliveryMode: StateFlow<RunMessageDeliveryMode> = _runMessageDeliveryMode.asStateFlow()

    private val _autoExpandReasoning = MutableStateFlow(true)
    val autoExpandReasoning: StateFlow<Boolean> = _autoExpandReasoning.asStateFlow()

    private val _autoCollapseReasoningDone = MutableStateFlow(false)
    val autoCollapseReasoningDone: StateFlow<Boolean> = _autoCollapseReasoningDone.asStateFlow()

    private val _sidebarSessionGroupExpansion = MutableStateFlow(SidebarSessionGroupPreference.DEFAULT_EXPANDED)
    val sidebarSessionGroupExpansion: StateFlow<Set<SidebarSessionGroupPreference>> = _sidebarSessionGroupExpansion.asStateFlow()

    // 初始值与 GeneralSettingsRepository.DEFAULT_COMPACTION_THRESHOLD_PERCENT 一致，避免设置页首帧闪旧默认。
    private val _compactionThresholdPercent = MutableStateFlow(75)
    val compactionThresholdPercent: StateFlow<Int> = _compactionThresholdPercent.asStateFlow()

    // 压缩时自动存入记忆；默认开启，与 GeneralSettingsRepository 默认一致，避免首帧闪关。
    private val _compactionMemoryEnabled = MutableStateFlow(true)
    val compactionMemoryEnabled: StateFlow<Boolean> = _compactionMemoryEnabled.asStateFlow()

    private val _sendFileMaxSizeMb = MutableStateFlow(100)
    val sendFileMaxSizeMb: StateFlow<Int> = _sendFileMaxSizeMb.asStateFlow()

    private val _goalMaxTurns = MutableStateFlow(50)
    val goalMaxTurns: StateFlow<Int> = _goalMaxTurns.asStateFlow()
    private val _goalMaxTokens = MutableStateFlow(500_000)
    val goalMaxTokens: StateFlow<Int> = _goalMaxTokens.asStateFlow()

    private val _goalProMode = MutableStateFlow(false)
    val goalProMode: StateFlow<Boolean> = _goalProMode.asStateFlow()

    private val _reasoningMaxDurationSec = MutableStateFlow(0)
    val reasoningMaxDurationSec: StateFlow<Int> = _reasoningMaxDurationSec.asStateFlow()

    private val _reasoningMaxTokens = MutableStateFlow(0)
    val reasoningMaxTokens: StateFlow<Int> = _reasoningMaxTokens.asStateFlow()

    private val _toolLoopRepeatLimit = MutableStateFlow(ReasoningLoopDefaults.DEFAULT_TOOL_LOOP_REPEAT_LIMIT)
    val toolLoopRepeatLimit: StateFlow<Int> = _toolLoopRepeatLimit.asStateFlow()

    private val _loopDetectionEnabled = MutableStateFlow(false)
    val loopDetectionEnabled: StateFlow<Boolean> = _loopDetectionEnabled.asStateFlow()

    private val _loopDetectionMode = MutableStateFlow(LoopDetectionMode.LOCAL_WITH_JUDGE)
    val loopDetectionMode: StateFlow<LoopDetectionMode> = _loopDetectionMode.asStateFlow()

    private val _loopJudgeProviderId = MutableStateFlow("")
    val loopJudgeProviderId: StateFlow<String> = _loopJudgeProviderId.asStateFlow()

    private val _loopJudgeModel = MutableStateFlow("")
    val loopJudgeModel: StateFlow<String> = _loopJudgeModel.asStateFlow()

    private val _deleteExternalWorkspaceSessions = MutableStateFlow(false)
    val deleteExternalWorkspaceSessions: StateFlow<Boolean> = _deleteExternalWorkspaceSessions.asStateFlow()

    /** 用户选择的应用语言 tag（null 表示跟随系统）。 */
    private val _languageTag = MutableStateFlow<String?>(null)
    val languageTag: StateFlow<String?> = _languageTag.asStateFlow()

    /** 「提示词」页公告内容（跟随界面语言），与 [promptsAnnouncementOutdated] 配套供弹窗渲染。 */
    private val _promptsAnnouncementText = MutableStateFlow("")
    val promptsAnnouncementText: StateFlow<String> = _promptsAnnouncementText.asStateFlow()

    /** 「提示词」页公告是否需要弹出：本地未存哈希或与当前内容哈希不一致（内容更新过）时为 true。 */
    private val _promptsAnnouncementOutdated = MutableStateFlow(false)
    val promptsAnnouncementOutdated: StateFlow<Boolean> = _promptsAnnouncementOutdated.asStateFlow()

    override fun onAttached() {
        // 「提示词」页公告同样按「内容哈希比对」判断是否弹出。
        viewModelScope.launch {
            combine(_languageTag, generalSettingsRepository.promptsAnnouncementShownHashFlow) { tag, storedHash ->
                val text = loadPromptsAnnouncement(context, tag)
                _promptsAnnouncementText.value = text
                _promptsAnnouncementOutdated.value = storedHash != sha256(text)
            }.collect {}
        }

        viewModelScope.launch {
            keepaliveSettingsRepository.enabledFlow.collectLatest {
                _keepaliveEnabled.value = it
            }
        }

        viewModelScope.launch {
            screenOnSettingsRepository.enabledFlow.collectLatest {
                _screenOnEnabled.value = it
            }
        }

        viewModelScope.launch {
            screenCaptureSettingsRepository.blockedFlow.collectLatest {
                _screenCaptureBlocked.value = it
            }
        }

        viewModelScope.launch {
            agentSoundSettingsRepository.enabledFlow.collectLatest {
                _agentSoundEnabled.value = it
            }
        }

        viewModelScope.launch {
            liveNotificationSettingsRepository.enabledFlow.collectLatest {
                _liveNotificationEnabled.value = it
            }
        }

        viewModelScope.launch {
            approvalNotificationSettingsRepository.enabledFlow.collectLatest {
                _approvalNotificationEnabled.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.autoRemoveStaleModelsFlow.collectLatest {
                _autoRemoveStaleModels.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.startupSessionModeFlow.collectLatest {
                _startupSessionMode.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.defaultSessionModeFlow.collectLatest {
                _defaultSessionMode.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.firstByteTimeoutSecFlow.collectLatest {
                _firstByteTimeoutSec.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.streamIdleTimeoutSecFlow.collectLatest {
                _streamIdleTimeoutSec.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.maxNetworkRetriesFlow.collectLatest {
                _maxNetworkRetries.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.retryBaseDelaySecFlow.collectLatest {
                _retryBaseDelaySec.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.retryMaxDelaySecFlow.collectLatest {
                _retryMaxDelaySec.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.sftpChannelLimitFlow.collectLatest {
                _sftpChannelLimit.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.sandboxKeepaliveEnabledFlow.collectLatest {
                _sandboxKeepaliveEnabled.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.subagentMaxRunningFlow.collectLatest {
                _subagentMaxRunning.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.enterToSendFlow.collectLatest {
                _enterToSend.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.superIslandEnabledFlow.collectLatest {
                _superIslandEnabled.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.floatingWindowSettingsFlow.collectLatest {
                _floatingWindowSettings.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.runMessageDeliveryModeFlow.collectLatest {
                _runMessageDeliveryMode.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.autoExpandReasoningFlow.collectLatest {
                _autoExpandReasoning.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.autoCollapseReasoningDoneFlow.collectLatest {
                _autoCollapseReasoningDone.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.sidebarSessionGroupExpansionFlow.collectLatest {
                _sidebarSessionGroupExpansion.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.compactionThresholdPercentFlow.collectLatest {
                _compactionThresholdPercent.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.compactionMemoryEnabledFlow.collectLatest {
                _compactionMemoryEnabled.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.sendFileMaxSizeMbFlow.collectLatest {
                _sendFileMaxSizeMb.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.goalMaxTurnsFlow.collectLatest {
                _goalMaxTurns.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.goalMaxTokensFlow.collectLatest {
                _goalMaxTokens.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.goalProModeFlow.collectLatest {
                _goalProMode.value = it
            }
        }

        viewModelScope.launch {
            generalSettingsRepository.deleteExternalWorkspaceSessionsFlow.collectLatest {
                _deleteExternalWorkspaceSessions.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.maxReasoningDurationSecFlow.collectLatest {
                _reasoningMaxDurationSec.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.maxReasoningTokensFlow.collectLatest {
                _reasoningMaxTokens.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.toolLoopRepeatLimitFlow.collectLatest {
                _toolLoopRepeatLimit.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.detectionEnabledFlow.collectLatest {
                _loopDetectionEnabled.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.detectionModeFlow.collectLatest {
                _loopDetectionMode.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.judgeProviderIdFlow.collectLatest {
                _loopJudgeProviderId.value = it
            }
        }

        viewModelScope.launch {
            reasoningLoopSettingsRepository.judgeModelFlow.collectLatest {
                _loopJudgeModel.value = it
            }
        }

        viewModelScope.launch {
            languageSettingsRepository.languageFlow.collectLatest {
                _languageTag.value = it
            }
        }
    }

    // 仅持久化标志位——启停 Service 由 AIEditorApp 监听 enabledFlow 统一完成。
    fun setKeepaliveEnabled(enabled: Boolean) {
        viewModelScope.launch {
            keepaliveSettingsRepository.setEnabled(enabled)
        }
    }

    // 仅持久化标志位——窗口 FLAG_KEEP_SCREEN_ON 的增删由 MainActivity 监听 enabledFlow 统一完成。
    fun setScreenOnEnabled(enabled: Boolean) {
        viewModelScope.launch {
            screenOnSettingsRepository.setEnabled(enabled)
        }
    }

    // 仅持久化标志位——各窗口 FLAG_SECURE 的增删由窗口持有者监听 blockedFlow 即时完成。
    fun setScreenCaptureBlocked(blocked: Boolean) {
        viewModelScope.launch {
            screenCaptureSettingsRepository.setBlocked(blocked)
        }
    }

    fun setAgentSoundEnabled(enabled: Boolean) {
        viewModelScope.launch {
            agentSoundSettingsRepository.setEnabled(enabled)
        }
    }

    fun setLiveNotificationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            liveNotificationSettingsRepository.setEnabled(enabled)
        }
    }

    fun setApprovalNotificationEnabled(enabled: Boolean) {
        viewModelScope.launch {
            approvalNotificationSettingsRepository.setEnabled(enabled)
        }
    }

    /** 拉取模型成功后是否自动移除远端已不存在的本地模型。 */
    fun setAutoRemoveStaleModels(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setAutoRemoveStaleModels(enabled)
        }
    }

    /** 启动（含切换工作区）时进入新会话还是最近会话。 */
    fun setStartupSessionMode(mode: StartupSessionMode) {
        viewModelScope.launch {
            generalSettingsRepository.setStartupSessionMode(mode)
        }
    }

    /** 新会话的初始模式：固定 BUILD / PLAN / AUTO，或记住上次手动切换的模式。 */
    fun setDefaultSessionMode(mode: DefaultSessionMode) {
        viewModelScope.launch {
            generalSettingsRepository.setDefaultSessionMode(mode)
        }
    }

    /** 流式请求首字超时（秒）；0 表示不限制。 */
    fun setFirstByteTimeoutSec(sec: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setFirstByteTimeoutSec(sec)
        }
    }

    /** 流式响应相邻数据块间隔超时（秒）；0 表示不限制。 */
    fun setStreamIdleTimeoutSec(sec: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setStreamIdleTimeoutSec(sec)
        }
    }

    /** 网络请求最大重试次数；0 表示不重试。 */
    fun setMaxNetworkRetries(count: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setMaxNetworkRetries(count)
        }
    }

    /** 重试退避的首次等待（秒），之后逐次翻倍；0 表示不等待。 */
    fun setRetryBaseDelaySec(sec: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setRetryBaseDelaySec(sec)
        }
    }

    /** 重试退避的单次等待上限（秒）。 */
    fun setRetryMaxDelaySec(sec: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setRetryMaxDelaySec(sec)
        }
    }

    /** 远程模式下并发的 SFTP 通道上限。 */
    fun setSftpChannelLimit(limit: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setSftpChannelLimit(limit)
        }
    }

    /** InstaBox 沙箱保活开关：仅对 InstaBox 主机生效，可随时开关，不影响连接。 */
    fun setSandboxKeepaliveEnabled(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setSandboxKeepaliveEnabled(enabled)
        }
    }

    /** 每个会话同时运行的子代理上限。 */
    fun setSubagentMaxRunning(limit: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setSubagentMaxRunning(limit)
        }
    }

    /** 回车键是否直接发送消息。 */
    fun setEnterToSend(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setEnterToSend(enabled)
        }
    }

    /** 顶部超级岛开关；默认开启。 */
    fun setSuperIslandEnabled(enabled: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setSuperIslandEnabled(enabled) }
    }

    fun setFloatingWindowEnabled(enabled: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowEnabled(enabled) }
    }

    fun setFloatingWindowSizeDp(sizeDp: Int) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowSizeDp(sizeDp) }
    }

    fun setFloatingWindowOpacityPercent(percent: Int) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowOpacityPercent(percent) }
    }

    fun setFloatingWindowOnlyInBackground(only: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowOnlyInBackground(only) }
    }

    fun setFloatingWindowEdgeDock(enabled: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowEdgeDock(enabled) }
    }

    fun setFloatingWindowShowText(show: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowShowText(show) }
    }

    fun setFloatingWindowShowStatusDot(show: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowShowStatusDot(show) }
    }

    fun setFloatingWindowShowContextInfo(show: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowShowContextInfo(show) }
    }

    fun setFloatingWindowShowSshInfo(show: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowShowSshInfo(show) }
    }

    fun setFloatingWindowShowRemoteStatsInfo(show: Boolean) {
        viewModelScope.launch { generalSettingsRepository.setFloatingWindowShowRemoteStatsInfo(show) }
    }

    /** 运行中发送文字：排队等待下一轮或插入当前对话。 */
    fun setRunMessageDeliveryMode(mode: RunMessageDeliveryMode) {
        viewModelScope.launch {
            generalSettingsRepository.setRunMessageDeliveryMode(mode)
        }
    }

    /** 思考卡片是否默认展开正文。 */
    fun setAutoCollapseReasoningDone(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setAutoCollapseReasoningDone(enabled)
        }
    }

    fun setAutoExpandReasoning(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setAutoExpandReasoning(enabled)
        }
    }

    /** 切换侧边栏某个会话分组的默认展开状态。 */
    fun setSidebarSessionGroupExpanded(group: SidebarSessionGroupPreference, expanded: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setSidebarSessionGroupExpanded(group, expanded)
        }
    }

    /** 自动压缩触发阈值（上下文窗口百分比，1..100）。 */
    fun setCompactionThresholdPercent(percent: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setCompactionThresholdPercent(percent)
        }
    }

    /** 压缩时是否自动把要点存入记忆（默认开）。 */
    fun setCompactionMemoryEnabled(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setCompactionMemoryEnabled(enabled)
        }
    }

    /** sendFile 单个文件大小上限（MB，不小于 1）。 */
    fun setSendFileMaxSizeMb(mb: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setSendFileMaxSizeMb(mb)
        }
    }

    /** goal 自主循环最大续跑轮数（不小于 1）。 */
    fun setGoalMaxTurns(turns: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setGoalMaxTurns(turns)
        }
    }

    /** 目标 Pro 模式开关（默认关）。 */
    fun setGoalProMode(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setGoalProMode(enabled)
        }
    }

    /** goal 自主循环 token 预算（不小于 1000）。 */
    fun setGoalMaxTokens(tokens: Int) {
        viewModelScope.launch {
            generalSettingsRepository.setGoalMaxTokens(tokens)
        }
    }

    /** 移除外部本地工作区时是否一并删除其聊天记录。 */
    fun setDeleteExternalWorkspaceSessions(enabled: Boolean) {
        viewModelScope.launch {
            generalSettingsRepository.setDeleteExternalWorkspaceSessions(enabled)
        }
    }

    /** 单轮思考最长时长（秒）；0 表示按思考档位默认，非 0 夹在 10..1800。 */
    fun setReasoningMaxDurationSec(sec: Int) {
        viewModelScope.launch {
            reasoningLoopSettingsRepository.setMaxReasoningDurationSec(sec)
        }
    }

    /** 单轮思考 token 上限；0 表示按模型默认，非 0 夹在 256..65536。 */
    fun setReasoningMaxTokens(tokens: Int) {
        viewModelScope.launch {
            reasoningLoopSettingsRepository.setMaxReasoningTokens(tokens)
        }
    }

    /** 同一工具相同参数连续次数阈值（2..10，默认 3）。 */
    fun setToolLoopRepeatLimit(limit: Int) {
        viewModelScope.launch {
            reasoningLoopSettingsRepository.setToolLoopRepeatLimit(limit)
        }
    }

    /** 重复思考检测总开关；关了完全不检测不打断。 */
    fun setLoopDetectionEnabled(enabled: Boolean) {
        viewModelScope.launch { reasoningLoopSettingsRepository.setDetectionEnabled(enabled) }
    }

    /** 重复思考检测方式（仅本地 / 本地+辅助确认 / 仅辅助）。 */
    fun setLoopDetectionMode(mode: LoopDetectionMode) {
        viewModelScope.launch { reasoningLoopSettingsRepository.setDetectionMode(mode) }
    }

    /** 辅助判定模型（供应商已添加模型中选）。 */
    fun setLoopJudgeModel(providerId: String, model: String) {
        viewModelScope.launch { reasoningLoopSettingsRepository.setJudgeModel(providerId, model) }
    }

    fun clearLoopJudgeModel() {
        viewModelScope.launch { reasoningLoopSettingsRepository.clearJudgeModel() }
    }

    /** 设置应用语言；tag 为空字符串或 null 表示跟随系统。 */
    fun setLanguage(tag: String?) {
        viewModelScope.launch {
            languageSettingsRepository.setLanguage(tag?.takeIf { it.isNotBlank() })
        }
    }

    /** 标记「提示词」页公告已展示；与容器公告同理，内容更新（哈希变）后自动重新弹。 */
    fun markPromptsAnnouncementShown() {
        viewModelScope.launch {
            generalSettingsRepository.markPromptsAnnouncementShown(sha256(_promptsAnnouncementText.value))
        }
    }
}

/** 读取「提示词」页公告 md（zh 用中文版，其余英文版）；读取失败返回空串（空内容不弹窗）。 */
private fun loadPromptsAnnouncement(context: Context, languageTag: String?): String {
    val lang = languageTag?.takeIf { it.isNotBlank() } ?: java.util.Locale.getDefault().language
    val zh = lang.startsWith("zh", ignoreCase = true)
    return runCatching {
        context.assets.open("announcements/prompts-guide.${if (zh) "zh" else "en"}.md")
            .bufferedReader().use { it.readText() }
    }.getOrDefault("")
}
