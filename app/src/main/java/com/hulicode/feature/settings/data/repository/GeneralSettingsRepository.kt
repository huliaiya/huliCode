package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hulicode.core.datastore.preferencesCorruptionHandler
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.domain.model.AgentMode
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.preferences.SessionModeMemory
import com.hulicode.feature.agent.domain.provider.RetryBackoff
import com.hulicode.feature.execution.domain.DEFAULT_REMOTE_SYSTEM_STATS_ENABLED
import com.hulicode.feature.execution.domain.DEFAULT_SANDBOX_KEEPALIVE_ENABLED
import com.hulicode.feature.execution.domain.DEFAULT_SFTP_CHANNEL_LIMIT
import com.hulicode.feature.settings.domain.model.DefaultSessionMode
import com.hulicode.feature.settings.domain.model.RunMessageDeliveryMode
import com.hulicode.feature.settings.domain.model.SidebarSessionGroupPreference
import com.hulicode.feature.settings.domain.model.StartupSessionMode
import com.hulicode.feature.settings.domain.model.explicitMode
import com.hulicode.feature.settings.domain.model.resolveNewSessionMode
import com.hulicode.feature.workspace.domain.WorkspaceRemovalSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.generalDataStore by preferencesDataStore(
    name = "general_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

/** 远程模式下并发的 SFTP 通道上限范围；默认值见 execution 的 [com.hulicode.feature.execution.domain.SshTuning]。 */
internal const val MIN_SFTP_CHANNEL_LIMIT = 1
internal const val MAX_SFTP_CHANNEL_LIMIT = 20

/** 重试基础延迟与最大延迟的可调上限（秒）。 */
internal const val MAX_RETRY_DELAY_SEC = 3600

/** 重试退避首次等待默认 1 秒、单次上限默认 10 秒，与 DEFAULT_RETRY_BACKOFF 一致。 */
internal const val DEFAULT_RETRY_BASE_DELAY_SEC = 1
internal const val DEFAULT_RETRY_MAX_DELAY_SEC = 10

/** 每个会话同时运行的子代理上限：默认 20，可调范围 1..100。 */
internal const val DEFAULT_SUBAGENT_MAX_RUNNING = 20
internal const val MIN_SUBAGENT_MAX_RUNNING = 1
internal const val MAX_SUBAGENT_MAX_RUNNING = 100

/**
 * 「偏好设置」里的用户偏好。
 *
 * 包括：拉取模型成功后是否自动移除远端已不存在的本地模型（默认开启）、
 * 启动时进入新会话还是最近会话（默认新开会话）、新会话的初始模式（默认 BUILD，可选 PLAN / AUTO 或记住上次手动切换的模式）、
 * 首字 / 数据块间隔超时（秒）、
 * 网络请求的最大重试次数（默认 6）与重试退避的基础 / 最大延迟（默认 1 秒 / 10 秒）、回车发送、思考卡片是否默认展开（默认开启）、
 * 自动压缩阈值、sendFile 单个文件大小上限（默认 100MB）、
 * 移除外部本地工作区时是否一并删除其聊天记录（默认关闭）、
 * 远程模式下并发的 SFTP 通道上限（默认 3）、
 * InstaBox 沙箱保活开关（默认开启，仅对 InstaBox 主机生效），
 * 以及每个会话同时运行的子代理上限（默认 20）。
 * DataStore 用法与 [KeepaliveSettingsRepository] 一致。
 */
@Singleton
class GeneralSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) : AgentRuntimeSettings, WorkspaceRemovalSettings, SessionModeMemory {
    companion object {
        private val AUTO_REMOVE_STALE_MODELS_KEY = booleanPreferencesKey("auto_remove_stale_models")
        private val STARTUP_SESSION_MODE_KEY = stringPreferencesKey("startup_session_mode")
        private val DEFAULT_SESSION_MODE_KEY = stringPreferencesKey("default_session_mode")
        private val LAST_SESSION_MODE_KEY = stringPreferencesKey("last_session_mode")
        private val FIRST_BYTE_TIMEOUT_SEC_KEY = intPreferencesKey("first_byte_timeout_sec")
        private val STREAM_IDLE_TIMEOUT_SEC_KEY = intPreferencesKey("stream_idle_timeout_sec")
        private val MAX_NETWORK_RETRIES_KEY = intPreferencesKey("max_network_retries")
        private val RETRY_BASE_DELAY_SEC_KEY = intPreferencesKey("retry_base_delay_sec")
        private val RETRY_MAX_DELAY_SEC_KEY = intPreferencesKey("retry_max_delay_sec")
        private val SFTP_CHANNEL_LIMIT_KEY = intPreferencesKey("sftp_channel_limit")
        private val SANDBOX_KEEPALIVE_ENABLED_KEY = booleanPreferencesKey("sandbox_keepalive_enabled")
        private val REMOTE_SYSTEM_STATS_ENABLED_KEY = booleanPreferencesKey("remote_system_stats_enabled")
        private val SUBAGENT_MAX_RUNNING_KEY = intPreferencesKey("subagent_max_running")
        private val ENTER_TO_SEND_KEY = booleanPreferencesKey("enter_to_send")
        private val SUPER_ISLAND_ENABLED_KEY = booleanPreferencesKey("super_island_enabled")
        private val FLOATING_WINDOW_ENABLED_KEY = booleanPreferencesKey("floating_window_enabled")
        private val FLOATING_WINDOW_SIZE_DP_KEY = intPreferencesKey("floating_window_size_dp")
        private val FLOATING_WINDOW_OPACITY_KEY = intPreferencesKey("floating_window_opacity_percent")
        private val FLOATING_WINDOW_ONLY_BACKGROUND_KEY = booleanPreferencesKey("floating_window_only_background")
        private val FLOATING_WINDOW_EDGE_DOCK_KEY = booleanPreferencesKey("floating_window_edge_dock")
        private val FLOATING_WINDOW_SHOW_TEXT_KEY = booleanPreferencesKey("floating_window_show_text")
        private val FLOATING_WINDOW_SHOW_STATUS_DOT_KEY = booleanPreferencesKey("floating_window_show_status_dot")
        private val FLOATING_WINDOW_SHOW_CONTEXT_INFO_KEY = booleanPreferencesKey("floating_window_show_context_info")
        private val FLOATING_WINDOW_SHOW_SSH_INFO_KEY = booleanPreferencesKey("floating_window_show_ssh_info")
        private val FLOATING_WINDOW_SHOW_REMOTE_STATS_INFO_KEY = booleanPreferencesKey("floating_window_show_remote_stats_info")
        private val FLOATING_WINDOW_X_KEY = intPreferencesKey("floating_window_x")
        private val FLOATING_WINDOW_Y_KEY = intPreferencesKey("floating_window_y")
        private val RUN_MESSAGE_DELIVERY_MODE_KEY = stringPreferencesKey("run_message_delivery_mode")
        private val AUTO_EXPAND_REASONING_KEY = booleanPreferencesKey("auto_expand_reasoning")
        private val AUTO_COLLAPSE_REASONING_DONE_KEY = booleanPreferencesKey("auto_collapse_reasoning_done")
        private val SIDEBAR_SESSION_GROUP_EXPANSION_KEY = stringSetPreferencesKey("sidebar_session_group_expansion")
        private val COMPACTION_THRESHOLD_PERCENT_KEY = intPreferencesKey("compaction_threshold_percent")
        private val COMPACTION_MEMORY_ENABLED_KEY = booleanPreferencesKey("compaction_memory_enabled")
        private val SENDFILE_MAX_SIZE_MB_KEY = intPreferencesKey("sendfile_max_size_mb")
        private val GOAL_MAX_TURNS_KEY = intPreferencesKey("goal_max_turns")
        private val GOAL_MAX_TOKENS_KEY = intPreferencesKey("goal_max_tokens")
        private val GOAL_PRO_MODE_KEY = booleanPreferencesKey("goal_pro_mode")
        private val DELETE_EXTERNAL_WORKSPACE_SESSIONS_KEY = booleanPreferencesKey("delete_external_workspace_sessions")
        /** 「提示词」页使用说明公告已展示内容的哈希；无值或与当前内容哈希不一致时重新弹出。 */
        private val PROMPTS_ANNOUNCEMENT_SHOWN_HASH_KEY = stringPreferencesKey("prompts_announcement_shown_hash")

        /** 首字超时默认 5 分钟，与原硬编码值一致。 */
        private const val DEFAULT_FIRST_BYTE_TIMEOUT_SEC = 300

        /** 数据块间隔超时默认 5 分钟：服务端静默时能自行断开并重试，避免本轮永久停在「执行中」。 */
        private const val DEFAULT_STREAM_IDLE_TIMEOUT_SEC = 300

        /** 网络重试次数默认 6，与原硬编码值一致。 */
        private const val DEFAULT_MAX_NETWORK_RETRIES = 6

        /** 自动压缩阈值默认 85%：接近窗口才压缩，没满不压；已存用户值不覆盖。 */
        private const val DEFAULT_COMPACTION_THRESHOLD_PERCENT = 85

        /** sendFile 单个文件大小上限默认 100MB，与原硬编码值一致。 */
        private const val DEFAULT_SENDFILE_MAX_SIZE_MB = 100

        /** goal 自主循环最大续跑轮数默认 50。 */
        private const val DEFAULT_GOAL_MAX_TURNS = 50

        /** goal 自主循环 token 预算默认 500k（按输入+输出累计）。 */
        private const val DEFAULT_GOAL_MAX_TOKENS = 500_000

        /** goal 预算硬上限：此前只有下限，AI 经 appControl 可写 Int.MAX 变相取消预算。 */
        const val MAX_GOAL_MAX_TURNS = 1_000
        const val MAX_GOAL_MAX_TOKENS = 100_000_000
    }

    /** 拉取模型后自动对齐本地列表的开关流；未设置时回退到 true（默认开启）。 */
    val autoRemoveStaleModelsFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[AUTO_REMOVE_STALE_MODELS_KEY] ?: true }

    suspend fun setAutoRemoveStaleModels(enabled: Boolean) {
        context.generalDataStore.edit { it[AUTO_REMOVE_STALE_MODELS_KEY] = enabled }
    }

    /** 启动时会话偏好流；未设置或值无法识别时回退到 [StartupSessionMode.NEW_SESSION]。 */
    val startupSessionModeFlow: Flow<StartupSessionMode> = context.generalDataStore.data.map { prefs ->
        when (prefs[STARTUP_SESSION_MODE_KEY]) {
            StartupSessionMode.RECENT_SESSION.name -> StartupSessionMode.RECENT_SESSION
            else -> StartupSessionMode.NEW_SESSION
        }
    }

    suspend fun setStartupSessionMode(mode: StartupSessionMode) {
        context.generalDataStore.edit { it[STARTUP_SESSION_MODE_KEY] = mode.name }
    }

    /** 切换到工作区前读一次偏好，避免在会话初始化路径上多开一条收集流。 */
    override suspend fun startupSessionMode(): StartupSessionMode = startupSessionModeFlow.first()

    /** 备份快照：当前自动对齐开关。 */
    suspend fun autoRemoveStaleModelsSnapshot(): Boolean = autoRemoveStaleModelsFlow.first()

    /** 备份快照：当前启动时会话偏好名。 */
    suspend fun startupSessionModeSnapshot(): String = startupSessionModeFlow.first().name

    /** 从备份还原自动对齐开关。 */
    suspend fun restoreAutoRemoveStaleModels(enabled: Boolean) = setAutoRemoveStaleModels(enabled)

    /** 从备份还原启动时会话偏好；旧备份无此字段（null）或值无法识别时回退新开会话。 */
    suspend fun restoreStartupSessionMode(mode: String?) {
        setStartupSessionMode(
            StartupSessionMode.entries.firstOrNull { it.name == mode } ?: StartupSessionMode.NEW_SESSION
        )
    }

    /** 新会话初始模式偏好流；未设置或值无法识别时回退到 [DefaultSessionMode.BUILD]。 */
    val defaultSessionModeFlow: Flow<DefaultSessionMode> = context.generalDataStore.data.map { prefs ->
        DefaultSessionMode.entries.firstOrNull { it.name == prefs[DEFAULT_SESSION_MODE_KEY] } ?: DefaultSessionMode.BUILD
    }

    suspend fun setDefaultSessionMode(mode: DefaultSessionMode) {
        context.generalDataStore.edit { it[DEFAULT_SESSION_MODE_KEY] = mode.name }
    }

    /** 用户上次在工具栏手动切到的模式；从未切换过或值无法识别时为 null。 */
    private val lastSessionModeFlow: Flow<AgentMode?> = context.generalDataStore.data.map { prefs ->
        AgentMode.entries.firstOrNull { it.name == prefs[LAST_SESSION_MODE_KEY] }
    }

    /** 新建会话前读取一次初始模式。 */
    override suspend fun newSessionMode(): AgentMode =
        resolveNewSessionMode(defaultSessionModeFlow.first(), lastSessionModeFlow.first())

    /** 偏好里显式固定的新会话模式；「记住上次选择」时为 null。 */
    override suspend fun explicitSessionMode(): AgentMode? = defaultSessionModeFlow.first().explicitMode()

    /** 用户在工具栏手动切换模式后记录，供「记住上次选择」沿用。 */
    override suspend fun rememberUserMode(mode: AgentMode) {
        context.generalDataStore.edit { it[LAST_SESSION_MODE_KEY] = mode.name }
    }

    /** 备份快照：当前新会话初始模式偏好名。 */
    suspend fun defaultSessionModeSnapshot(): String = defaultSessionModeFlow.first().name

    /** 从备份还原新会话初始模式；旧备份无此字段（null）或值无法识别时回退 BUILD。 */
    suspend fun restoreDefaultSessionMode(mode: String?) {
        setDefaultSessionMode(DefaultSessionMode.entries.firstOrNull { it.name == mode } ?: DefaultSessionMode.BUILD)
    }

    /** 首字超时（秒）；0 表示不限制，未设置时回退到 300 秒。 */
    val firstByteTimeoutSecFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[FIRST_BYTE_TIMEOUT_SEC_KEY] ?: DEFAULT_FIRST_BYTE_TIMEOUT_SEC).coerceAtLeast(0)
    }

    /** 流式响应相邻数据块间隔超时（秒）；0 表示不限制，未设置时回退到 300 秒。 */
    val streamIdleTimeoutSecFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[STREAM_IDLE_TIMEOUT_SEC_KEY] ?: DEFAULT_STREAM_IDLE_TIMEOUT_SEC).coerceAtLeast(0)
    }

    suspend fun setFirstByteTimeoutSec(sec: Int) {
        context.generalDataStore.edit { it[FIRST_BYTE_TIMEOUT_SEC_KEY] = sec.coerceAtLeast(0) }
    }

    suspend fun setStreamIdleTimeoutSec(sec: Int) {
        context.generalDataStore.edit { it[STREAM_IDLE_TIMEOUT_SEC_KEY] = sec.coerceAtLeast(0) }
    }

    /** 装配 provider 前读取一次首字超时（毫秒）；0 表示不限制。 */
    override suspend fun firstByteTimeoutMs(): Long = firstByteTimeoutSecFlow.first() * 1000L

    /** 装配 provider 前读取一次数据块间隔超时（毫秒）；0 表示不限制。 */
    override suspend fun streamIdleTimeoutMs(): Long = streamIdleTimeoutSecFlow.first() * 1000L

    /** 备份快照：两个超时设置（秒）。 */
    suspend fun firstByteTimeoutSecSnapshot(): Int = firstByteTimeoutSecFlow.first()

    suspend fun streamIdleTimeoutSecSnapshot(): Int = streamIdleTimeoutSecFlow.first()

    suspend fun restoreFirstByteTimeoutSec(sec: Int) = setFirstByteTimeoutSec(sec)

    suspend fun restoreStreamIdleTimeoutSec(sec: Int) = setStreamIdleTimeoutSec(sec)

    /** 网络请求最大重试次数（不含首次请求）；0 表示不重试，未设置时回退到 6。 */
    val maxNetworkRetriesFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[MAX_NETWORK_RETRIES_KEY] ?: DEFAULT_MAX_NETWORK_RETRIES).coerceAtLeast(0)
    }

    suspend fun setMaxNetworkRetries(count: Int) {
        context.generalDataStore.edit { it[MAX_NETWORK_RETRIES_KEY] = count.coerceAtLeast(0) }
    }

    /** 远程模式下并发的 SFTP 通道数上限；未设置时回退到 [DEFAULT_SFTP_CHANNEL_LIMIT]。 */
    val sftpChannelLimitFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[SFTP_CHANNEL_LIMIT_KEY] ?: DEFAULT_SFTP_CHANNEL_LIMIT)
            .coerceIn(MIN_SFTP_CHANNEL_LIMIT, MAX_SFTP_CHANNEL_LIMIT)
    }

    suspend fun setSftpChannelLimit(limit: Int) {
        context.generalDataStore.edit {
            it[SFTP_CHANNEL_LIMIT_KEY] = limit.coerceIn(MIN_SFTP_CHANNEL_LIMIT, MAX_SFTP_CHANNEL_LIMIT)
        }
    }

    /** InstaBox 沙箱保活开关；未设置时回退到开启。仅对 InstaBox 主机生效，可随时切换不断开连接。 */
    val sandboxKeepaliveEnabledFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[SANDBOX_KEEPALIVE_ENABLED_KEY] ?: DEFAULT_SANDBOX_KEEPALIVE_ENABLED }

    suspend fun setSandboxKeepaliveEnabled(enabled: Boolean) {
        context.generalDataStore.edit { it[SANDBOX_KEEPALIVE_ENABLED_KEY] = enabled }
    }

    /** 远端系统负载/内存/CPU 轮询展示开关；未设置时回退到开启。 */
    val remoteSystemStatsEnabledFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[REMOTE_SYSTEM_STATS_ENABLED_KEY] ?: DEFAULT_REMOTE_SYSTEM_STATS_ENABLED }

    suspend fun setRemoteSystemStatsEnabled(enabled: Boolean) {
        context.generalDataStore.edit { it[REMOTE_SYSTEM_STATS_ENABLED_KEY] = enabled }
    }

    /** 每个会话同时运行的子代理上限；未设置时回退到 [DEFAULT_SUBAGENT_MAX_RUNNING]。 */
    val subagentMaxRunningFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[SUBAGENT_MAX_RUNNING_KEY] ?: DEFAULT_SUBAGENT_MAX_RUNNING)
            .coerceIn(MIN_SUBAGENT_MAX_RUNNING, MAX_SUBAGENT_MAX_RUNNING)
    }

    suspend fun setSubagentMaxRunning(limit: Int) {
        context.generalDataStore.edit {
            it[SUBAGENT_MAX_RUNNING_KEY] = limit.coerceIn(MIN_SUBAGENT_MAX_RUNNING, MAX_SUBAGENT_MAX_RUNNING)
        }
    }

    /** 派发子代理前读取一次并发上限。 */
    override suspend fun subagentMaxRunning(): Int = subagentMaxRunningFlow.first()

    /** 装配 provider 前读取一次最大重试次数。 */
    override suspend fun maxNetworkRetries(): Int = maxNetworkRetriesFlow.first()

    /** 备份快照：最大重试次数。 */
    suspend fun maxNetworkRetriesSnapshot(): Int = maxNetworkRetriesFlow.first()

    suspend fun restoreMaxNetworkRetries(count: Int) = setMaxNetworkRetries(count)

    /** 重试退避的首次等待（秒），之后逐次翻倍；未设置时回退到 1。 */
    val retryBaseDelaySecFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[RETRY_BASE_DELAY_SEC_KEY] ?: DEFAULT_RETRY_BASE_DELAY_SEC).coerceIn(0, MAX_RETRY_DELAY_SEC)
    }

    /** 重试退避的单次等待上限（秒）；未设置时回退到 10。 */
    val retryMaxDelaySecFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[RETRY_MAX_DELAY_SEC_KEY] ?: DEFAULT_RETRY_MAX_DELAY_SEC).coerceIn(0, MAX_RETRY_DELAY_SEC)
    }

    suspend fun setRetryBaseDelaySec(sec: Int) {
        context.generalDataStore.edit { it[RETRY_BASE_DELAY_SEC_KEY] = sec.coerceIn(0, MAX_RETRY_DELAY_SEC) }
    }

    suspend fun setRetryMaxDelaySec(sec: Int) {
        context.generalDataStore.edit { it[RETRY_MAX_DELAY_SEC_KEY] = sec.coerceIn(0, MAX_RETRY_DELAY_SEC) }
    }

    /** 装配 provider 前读取一次重试退避参数（毫秒）。 */
    override suspend fun retryBackoff(): RetryBackoff = RetryBackoff(
        baseDelayMs = retryBaseDelaySecFlow.first() * 1000L,
        maxDelayMs = retryMaxDelaySecFlow.first() * 1000L
    )

    /** 备份快照：重试退避的基础 / 最大延迟（秒）。 */
    suspend fun retryBaseDelaySecSnapshot(): Int = retryBaseDelaySecFlow.first()

    suspend fun retryMaxDelaySecSnapshot(): Int = retryMaxDelaySecFlow.first()

    suspend fun restoreRetryBaseDelaySec(sec: Int) = setRetryBaseDelaySec(sec)

    suspend fun restoreRetryMaxDelaySec(sec: Int) = setRetryMaxDelaySec(sec)

    /** 回车键是否直接发送消息；默认关闭（回车换行，由发送按钮发送）。 */
    val enterToSendFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[ENTER_TO_SEND_KEY] ?: false }

    suspend fun setEnterToSend(enabled: Boolean) {
        context.generalDataStore.edit { it[ENTER_TO_SEND_KEY] = enabled }
    }

    /** 系统超级岛状态显示；默认开启，关闭后不再向系统岛推送状态。 */
    val superIslandEnabledFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[SUPER_ISLAND_ENABLED_KEY] ?: true }

    suspend fun setSuperIslandEnabled(enabled: Boolean) {
        context.generalDataStore.edit { it[SUPER_ISLAND_ENABLED_KEY] = enabled }
    }

    /** 自带小狐狸悬浮窗：默认开启、贴边收起、前后台都显示（无悬浮窗权限时不显示，设置页引导授权）；用户关过则尊重已存值。 */
    val floatingWindowSettingsFlow: Flow<com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings> =
        context.generalDataStore.data.map { prefs ->
            com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings(
                enabled = prefs[FLOATING_WINDOW_ENABLED_KEY] ?: true,
                sizeDp = (prefs[FLOATING_WINDOW_SIZE_DP_KEY]
                    ?: com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.DEFAULT_SIZE_DP)
                    .coerceIn(
                        com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MIN_SIZE_DP,
                        com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MAX_SIZE_DP
                    ),
                opacityPercent = (prefs[FLOATING_WINDOW_OPACITY_KEY]
                    ?: com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.DEFAULT_OPACITY_PERCENT)
                    .coerceIn(
                        com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MIN_OPACITY_PERCENT,
                        com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MAX_OPACITY_PERCENT
                    ),
                onlyInBackground = prefs[FLOATING_WINDOW_ONLY_BACKGROUND_KEY] ?: false,
                edgeDockEnabled = prefs[FLOATING_WINDOW_EDGE_DOCK_KEY] ?: true,
                showText = prefs[FLOATING_WINDOW_SHOW_TEXT_KEY] ?: true,
                showStatusDot = prefs[FLOATING_WINDOW_SHOW_STATUS_DOT_KEY] ?: true,
                showContextInfo = prefs[FLOATING_WINDOW_SHOW_CONTEXT_INFO_KEY] ?: true,
                showSshInfo = prefs[FLOATING_WINDOW_SHOW_SSH_INFO_KEY] ?: true,
                showRemoteStatsInfo = prefs[FLOATING_WINDOW_SHOW_REMOTE_STATS_INFO_KEY] ?: true,
                positionX = prefs[FLOATING_WINDOW_X_KEY] ?: -1,
                positionY = prefs[FLOATING_WINDOW_Y_KEY] ?: -1
            )
        }

    suspend fun setFloatingWindowEnabled(enabled: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_ENABLED_KEY] = enabled }
    }

    suspend fun setFloatingWindowSizeDp(sizeDp: Int) {
        context.generalDataStore.edit {
            it[FLOATING_WINDOW_SIZE_DP_KEY] = sizeDp.coerceIn(
                com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MIN_SIZE_DP,
                com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MAX_SIZE_DP
            )
        }
    }

    suspend fun setFloatingWindowOpacityPercent(percent: Int) {
        context.generalDataStore.edit {
            it[FLOATING_WINDOW_OPACITY_KEY] = percent.coerceIn(
                com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MIN_OPACITY_PERCENT,
                com.hulicode.feature.agent.domain.preferences.FloatingWindowSettings.MAX_OPACITY_PERCENT
            )
        }
    }

    suspend fun setFloatingWindowOnlyInBackground(only: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_ONLY_BACKGROUND_KEY] = only }
    }

    suspend fun setFloatingWindowEdgeDock(enabled: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_EDGE_DOCK_KEY] = enabled }
    }

    suspend fun setFloatingWindowShowText(show: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_SHOW_TEXT_KEY] = show }
    }

    suspend fun setFloatingWindowShowStatusDot(show: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_SHOW_STATUS_DOT_KEY] = show }
    }

    suspend fun setFloatingWindowShowContextInfo(show: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_SHOW_CONTEXT_INFO_KEY] = show }
    }

    suspend fun setFloatingWindowShowSshInfo(show: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_SHOW_SSH_INFO_KEY] = show }
    }

    suspend fun setFloatingWindowShowRemoteStatsInfo(show: Boolean) {
        context.generalDataStore.edit { it[FLOATING_WINDOW_SHOW_REMOTE_STATS_INFO_KEY] = show }
    }

    suspend fun saveFloatingWindowPosition(x: Int, y: Int) {
        context.generalDataStore.edit {
            it[FLOATING_WINDOW_X_KEY] = x
            it[FLOATING_WINDOW_Y_KEY] = y
        }
    }

    /** 运行中发送文字的处理方式；未设置时默认排队（QUEUE）。 */
    val runMessageDeliveryModeFlow: Flow<RunMessageDeliveryMode> =
        context.generalDataStore.data.map { prefs ->
            when (prefs[RUN_MESSAGE_DELIVERY_MODE_KEY]) {
                RunMessageDeliveryMode.INTERJECT.name -> RunMessageDeliveryMode.INTERJECT
                else -> RunMessageDeliveryMode.QUEUE
            }
        }

    suspend fun setRunMessageDeliveryMode(mode: RunMessageDeliveryMode) {
        context.generalDataStore.edit { it[RUN_MESSAGE_DELIVERY_MODE_KEY] = mode.name }
    }

    /** 发送前读取一次运行中消息处理方式。 */
    override suspend fun runMessageDeliveryMode(): RunMessageDeliveryMode = runMessageDeliveryModeFlow.first()

    /** 思考卡片是否默认展开正文；默认开启。 */
    override val autoExpandReasoningFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[AUTO_EXPAND_REASONING_KEY] ?: true }

    suspend fun setAutoExpandReasoning(enabled: Boolean) {
        context.generalDataStore.edit { it[AUTO_EXPAND_REASONING_KEY] = enabled }
    }

    /** 思考完成后自动收回卡片；默认开启（可手动展开覆盖）。 */
    override val autoCollapseReasoningDoneFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[AUTO_COLLAPSE_REASONING_DONE_KEY] ?: true }

    suspend fun setAutoCollapseReasoningDone(enabled: Boolean) {
        context.generalDataStore.edit { it[AUTO_COLLAPSE_REASONING_DONE_KEY] = enabled }
    }

    /** 侧边栏默认展开的会话分组；未设置时只展开置顶与今天。 */
    val sidebarSessionGroupExpansionFlow: Flow<Set<SidebarSessionGroupPreference>> =
        context.generalDataStore.data.map { prefs ->
            val stored = prefs[SIDEBAR_SESSION_GROUP_EXPANSION_KEY]
                ?: return@map SidebarSessionGroupPreference.DEFAULT_EXPANDED
            stored.mapNotNull { name ->
                SidebarSessionGroupPreference.entries.firstOrNull { it.name == name }
            }.toSet()
        }

    suspend fun setSidebarSessionGroupExpansion(groups: Set<SidebarSessionGroupPreference>) {
        context.generalDataStore.edit {
            it[SIDEBAR_SESSION_GROUP_EXPANSION_KEY] = groups.map { group -> group.name }.toSet()
        }
    }

    /** 原子更新单个分组的默认展开状态，避免连续切换时后写覆盖前写。 */
    suspend fun setSidebarSessionGroupExpanded(
        group: SidebarSessionGroupPreference,
        expanded: Boolean
    ) {
        context.generalDataStore.edit { prefs ->
            val current = prefs[SIDEBAR_SESSION_GROUP_EXPANSION_KEY]
                ?.mapNotNull { name -> SidebarSessionGroupPreference.entries.firstOrNull { it.name == name } }
                ?.toSet()
                ?: SidebarSessionGroupPreference.DEFAULT_EXPANDED
            val updated = if (expanded) current + group else current - group
            prefs[SIDEBAR_SESSION_GROUP_EXPANSION_KEY] = updated.map { it.name }.toSet()
        }
    }

    /** 自动压缩触发阈值（上下文窗口的百分比）；默认 85，限定 1..100。已存过的用户值不被覆盖。 */
    val compactionThresholdPercentFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[COMPACTION_THRESHOLD_PERCENT_KEY] ?: DEFAULT_COMPACTION_THRESHOLD_PERCENT).coerceIn(1, 100)
    }

    suspend fun setCompactionThresholdPercent(percent: Int) {
        context.generalDataStore.edit { it[COMPACTION_THRESHOLD_PERCENT_KEY] = percent.coerceIn(1, 100) }
    }

    /** 压缩前读取一次触发阈值百分比。 */
    override suspend fun compactionThresholdPercent(): Int = compactionThresholdPercentFlow.first()

    /** 压缩时自动存入记忆开关；默认开启。 */
    val compactionMemoryEnabledFlow: Flow<Boolean> = context.generalDataStore.data.map {
        it[COMPACTION_MEMORY_ENABLED_KEY] ?: true
    }

    suspend fun setCompactionMemoryEnabled(enabled: Boolean) {
        context.generalDataStore.edit { it[COMPACTION_MEMORY_ENABLED_KEY] = enabled }
    }

    override suspend fun compactionMemoryEnabled(): Boolean = compactionMemoryEnabledFlow.first()

    /** 备份快照：回车发送开关与压缩阈值。 */
    suspend fun enterToSendSnapshot(): Boolean = enterToSendFlow.first()
    suspend fun superIslandEnabledSnapshot(): Boolean = superIslandEnabledFlow.first()

    suspend fun runMessageDeliveryModeSnapshot(): String = runMessageDeliveryModeFlow.first().name

    suspend fun compactionThresholdPercentSnapshot(): Int = compactionThresholdPercentFlow.first()

    suspend fun restoreEnterToSend(enabled: Boolean) = setEnterToSend(enabled)

    suspend fun restoreRunMessageDeliveryMode(mode: String?) {
        setRunMessageDeliveryMode(
            RunMessageDeliveryMode.entries.firstOrNull { it.name == mode } ?: RunMessageDeliveryMode.QUEUE
        )
    }

    suspend fun restoreCompactionThresholdPercent(percent: Int) = setCompactionThresholdPercent(percent)

    /** sendFile 单个文件大小上限（MB）；默认 100，下限 1，不设上限。 */
    override val sendFileMaxSizeMbFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[SENDFILE_MAX_SIZE_MB_KEY] ?: DEFAULT_SENDFILE_MAX_SIZE_MB).coerceAtLeast(1)
    }

    suspend fun setSendFileMaxSizeMb(mb: Int) {
        context.generalDataStore.edit { it[SENDFILE_MAX_SIZE_MB_KEY] = mb.coerceAtLeast(1) }
    }

    /** goal 自主循环最大续跑轮数；默认 50，下限 1。 */
    val goalMaxTurnsFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[GOAL_MAX_TURNS_KEY] ?: DEFAULT_GOAL_MAX_TURNS).coerceIn(1, MAX_GOAL_MAX_TURNS)
    }

    suspend fun setGoalMaxTurns(turns: Int) {
        context.generalDataStore.edit { it[GOAL_MAX_TURNS_KEY] = turns.coerceIn(1, MAX_GOAL_MAX_TURNS) }
    }

    /** 启动 goal 循环前读取一次轮次上限。 */
    override suspend fun goalMaxTurns(): Int = goalMaxTurnsFlow.first()

    /** 目标 Pro 模式开关；默认关闭，开启后目标运行遇错自动重试直到完成或手动停止。 */
    val goalProModeFlow: Flow<Boolean> = context.generalDataStore.data.map {
        it[GOAL_PRO_MODE_KEY] ?: false
    }

    suspend fun setGoalProMode(enabled: Boolean) {
        context.generalDataStore.edit { it[GOAL_PRO_MODE_KEY] = enabled }
    }

    override suspend fun goalProMode(): Boolean = goalProModeFlow.first()

    suspend fun goalProModeSnapshot(): Boolean = goalProModeFlow.first()

    suspend fun restoreGoalProMode(enabled: Boolean) = setGoalProMode(enabled)

    /** goal 自主循环 token 预算（输入+输出累计）；默认 500000，下限 1000。 */
    val goalMaxTokensFlow: Flow<Int> = context.generalDataStore.data.map {
        (it[GOAL_MAX_TOKENS_KEY] ?: DEFAULT_GOAL_MAX_TOKENS).coerceIn(1000, MAX_GOAL_MAX_TOKENS)
    }

    suspend fun setGoalMaxTokens(tokens: Int) {
        context.generalDataStore.edit { it[GOAL_MAX_TOKENS_KEY] = tokens.coerceIn(1000, MAX_GOAL_MAX_TOKENS) }
    }

    /** 启动 goal 循环前读取一次 token 预算。 */
    override suspend fun goalMaxTokens(): Int = goalMaxTokensFlow.first()

    /** 执行 sendFile 前读取一次单个文件大小上限（MB）。 */
    override suspend fun sendFileMaxSizeMb(): Int = sendFileMaxSizeMbFlow.first()

    /** 备份快照：sendFile 单个文件大小上限。 */
    suspend fun sendFileMaxSizeMbSnapshot(): Int = sendFileMaxSizeMbFlow.first()

    suspend fun restoreSendFileMaxSizeMb(mb: Int) = setSendFileMaxSizeMb(mb)

    /** 移除外部本地工作区时是否一并删除其聊天记录；默认关闭（仅解除关联、保留聊天记录）。 */
    override val deleteExternalWorkspaceSessionsFlow: Flow<Boolean> =
        context.generalDataStore.data.map { it[DELETE_EXTERNAL_WORKSPACE_SESSIONS_KEY] ?: false }

    suspend fun setDeleteExternalWorkspaceSessions(enabled: Boolean) {
        context.generalDataStore.edit { it[DELETE_EXTERNAL_WORKSPACE_SESSIONS_KEY] = enabled }
    }

    /** 移除外部工作区前读取一次该偏好。 */
    override suspend fun deleteExternalWorkspaceSessions(): Boolean = deleteExternalWorkspaceSessionsFlow.first()

    /** 「提示词」页公告已展示内容的哈希；无值表示从未展示过。 */
    val promptsAnnouncementShownHashFlow: Flow<String?> = context.generalDataStore.data.map { prefs ->
        prefs[PROMPTS_ANNOUNCEMENT_SHOWN_HASH_KEY]
    }

    suspend fun markPromptsAnnouncementShown(hash: String) {
        context.generalDataStore.edit { it[PROMPTS_ANNOUNCEMENT_SHOWN_HASH_KEY] = hash }
    }

    /** 备份快照：外部工作区聊天记录处理偏好。 */
    suspend fun deleteExternalWorkspaceSessionsSnapshot(): Boolean = deleteExternalWorkspaceSessionsFlow.first()

    suspend fun restoreDeleteExternalWorkspaceSessions(enabled: Boolean) = setDeleteExternalWorkspaceSessions(enabled)

    /**
     * 账号体系删除后 general_prefs 孤儿键清理（启动时一次性、幂等）：
     * 保守白名单只删旧账号/头像/排程专属键名，现有偏好键一律不动。
     */
    suspend fun purgeLegacyAccountKeys() {
        val orphanKeys = setOf(
            "huli_account_id", "huli_account_email", "huli_account_name",
            "huli_account_avatar", "huli_avatar_url", "huli_gateway_token",
            "huli_schedule", "account_id", "account_email", "account_name",
            "account_avatar", "account_token", "account_schedule",
            "avatar_url", "user_avatar"
        )
        // 异常兜底：清理失败不阻断启动，下次启动幂等重试；取消异常照常上抛。
        try {
            context.generalDataStore.edit { prefs ->
                val stale = prefs.asMap().keys.filter { it.name in orphanKeys }
                stale.forEach { prefs -= it }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w("GeneralSettings", "旧账号孤儿键清理失败（下次启动重试）", e)
        }
    }
}