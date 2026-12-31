package com.hulicode.feature.backup.domain

import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.permission.PermissionRule
import com.hulicode.feature.execution.domain.ContainerProfile
import com.hulicode.feature.settings.data.repository.SyncSettingsSnapshot
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 当前备份文件格式版本（v3 = 自描述加密文件头 + 兼容旧归档）；旧版本备份按缺失字段取默认值还原。 */
const val BACKUP_FORMAT_VERSION: Int = 3

/**
 * 单个模型的完整参数快照，键为「提供商ID:模型名」。
 *
 * 模型参数实际存放在设置模块的自定义模型元数据存储（cacheDir 下的
 * custom-model-metadata.json，系统清理缓存即丢失）与供应商的 `models` 列表里；
 * 备份必须把它连同模型名、窗口、单价、能力开关、思考档位、采样参数一起带走，否则换机后自定义单价/能力会归零。
 */
@Serializable
data class ModelParameterDto(
    /** 「提供商ID:模型名」复合键，与 CustomModelMetadataStore 的键一致。 */
    val key: String,
    val id: String,
    val providerId: String? = null,
    val displayName: String = "",
    val contextTokens: Int = 0,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val supportsTools: Boolean = false,
    val supportsVision: Boolean = false,
    val supportsReasoning: Boolean = false,
    val supportsCustomTemperature: Boolean = false,
    val supportsImageOutput: Boolean = false,
    /** 思考档位（low/medium/high 等）；null 或空表示无档位。 */
    val reasoningLevels: List<String>? = null,
    /** 思考是否可关闭。 */
    val reasoningCanDisable: Boolean = false,
    val reasoningBudgetMin: Int? = null,
    val reasoningBudgetMax: Int? = null,
    val reasoningDefaultLevel: String? = null,
    val inputCostUsdPerM: Double? = null,
    val outputCostUsdPerM: Double? = null,
    val cacheReadCostUsdPerM: Double? = null,
    val cacheWriteCostUsdPerM: Double? = null,
    /** 采样参数：当前应用尚未提供模型级采样设置，保留字段以便未来字段写入后随备份带走。 */
    val temperature: Double? = null,
    val topP: Double? = null,
    val maxOutputTokens: Int? = null,
    val modelType: String = "CHAT",
    val source: String = "INFERRED"
)

/** 技能目录中的一个文件（相对 skills 根目录的路径 + 文本内容）。 */
@Serializable
data class SkillFileDto(
    val path: String,
    val content: String
)

/** 提示词覆盖文件（`prompts.custom/` 下的文件，相对路径 + 文本内容）。 */
@Serializable
data class PromptFileDto(
    val path: String,
    val content: String
)

/** 插件安装记录快照：启停与来源，不含插件包本身。 */
@Serializable
data class PluginConfigDto(
    val id: String,
    val version: String,
    val enabled: Boolean,
    val installedAt: Long,
    val origin: String,
    val archiveSha256: String,
    val manifestSha256: String,
    val sourceId: String? = null,
    val sourceName: String? = null,
    val indexUrl: String? = null,
    val repository: String? = null,
    val official: Boolean = false,
    val dependenciesReady: Boolean = false,
    val dependenciesHash: String? = null,
    val dependencyFingerprint: String? = null,
    val sourceKind: String = "package",
    val devDirName: String? = null,
    val installRevision: String? = null,
    val hasThemes: Boolean = false
)

/** 自定义模型推理强度记忆（key = providerId:modelName → ReasoningEffort.name）。 */
@Serializable
data class ModelReasoningEffortDto(
    val key: String,
    val effort: String
)

/** 子代理模型档位（light/standard/strong 等 → providerId + model）。 */
@Serializable
data class SubagentTierDto(
    val tier: String,
    val providerId: String = "",
    val model: String = ""
)

/** 推送通知配置快照（枚举以字符串保存；smtpPassword 仅在包含密钥时写入）。 */
@Serializable
data class PushNotificationConfigDto(
    val enabled: Boolean = false,
    val notifyOnComplete: Boolean = true,
    val notifyOnFailure: Boolean = true,
    val notifyOnApproval: Boolean = true,
    val webhookEnabled: Boolean = false,
    val webhookType: String = "WECOM",
    val webhookUrl: String = "",
    val emailEnabled: Boolean = false,
    val smtpHost: String = "",
    val smtpPort: Int = 465,
    val smtpUsername: String = "",
    val smtpPassword: String? = null,
    val smtpFrom: String = "",
    val smtpTo: String = "",
    val smtpSecurity: String = "SSL"
)

/** 容器（含 InstaBox 远程工作区容器）配置快照。 */
@Serializable
data class ContainerConfigDto(
    val activeProfileId: String = "",
    val defaultContainerId: String = "",
    val customProfiles: List<ContainerProfile> = emptyList()
)

/** 全局代理配置（密码缺失或未包含密钥时不带密码）。 */
@Serializable
data class ProxyConfigDto(
    val enabled: Boolean = false,
    val type: String = "HTTP",
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String? = null,
    val noProxy: String = ""
)

/** 单个文件条目（配置目录里的一个文件：相对路径 + 文本内容）。 */
@Serializable
data class NamedFileDto(
    val path: String,
    val content: String
)

@Serializable
data class ExtraGeneralSettingsDto(
    val runMessageDeliveryMode: String? = null,
    val goalProMode: Boolean = false,
    val goalMaxTurns: Int = 0,
    val goalMaxTokens: Int = 0,
    val maxIterationsPerRun: Int = 0,
    val subagentMaxRunning: Int = 0,
    val autoExpandReasoning: Boolean = false,
    val autoCollapseReasoningDone: Boolean = false,
    val superIslandEnabled: Boolean = false,
    val floatingWindowEnabled: Boolean = false,
    val floatingWindowSizeDp: Int = 56,
    val floatingWindowOpacityPercent: Int = 100,
    val floatingWindowOnlyInBackground: Boolean = true,
    val floatingWindowEdgeDock: Boolean = false,
    val floatingWindowShowText: Boolean = true,
    val floatingWindowShowStatusDot: Boolean = true,
    val floatingWindowShowContextInfo: Boolean = true,
    val floatingWindowShowSshInfo: Boolean = true,
    val floatingWindowShowRemoteStatsInfo: Boolean = true
)

@Serializable
data class BackupTargetDto(
    val id: String,
    val name: String,
    val type: String,
    val endpoint: String,
    val basePath: String = "",
    val username: String = "",
    val password: String = "",
    val accessKey: String = "",
    val secretKey: String = "",
    val bucket: String = "",
    val region: String = "",
    val pathStyle: Boolean = true,
    val createdAt: Long = 0
)

@Serializable
data class ImBridgeDto(
    val configJson: String = "",
    val bindingsJson: String = "",
    /** 渠道密钥（键为原 prefs 键名）；仅勾「包含密钥」的加密备份携带。 */
    val secrets: Map<String, String> = emptyMap()
)

@Serializable
data class SshLoginKeyDto(
    val id: String,
    val name: String,
    val fingerprint: String? = null,
    /** 私钥口令；仅勾「包含密钥」时携带。 */
    val passphrase: String? = null,
    /** tar 内 sshkeys/ 下的文件名；未勾密钥时为空（只带索引与指纹）。 */
    val fileName: String = ""
)

@Serializable
data class AutoBackupDto(
    val frequency: String = "DAILY",
    val keepCount: Int = 7,
    /** 自动备份口令；仅勾「包含密钥」时携带。目录授权跨设备无效，不备份。 */
    val password: String? = null
)

/**
 * 备份快照：一次导出/导入的完整数据集。各 DTO 与 Room Entity 同构但解耦，避免序列化框架绑定到 Room。
 *
 * [schemaVersion] 记录导出时的 AgentDatabase 版本，导入时据此判断兼容性：
 * 备份版本 > 当前 App 版本则拒绝（字段可能缺失）；< 当前则允许（新字段取默认值）。
 */
@Serializable
data class BackupSnapshot(
    val schemaVersion: Int,
    val appVersion: String = "",
    val createdAt: Long,
    val providers: List<ProviderDto> = emptyList(),
    val remoteConnections: List<RemoteConnectionDto> = emptyList(),
    val remoteMounts: List<RemoteMountDto> = emptyList(),
    val chatSessions: List<ChatSessionDto> = emptyList(),
    val agentMessages: List<AgentMessageDto> = emptyList(),
    val todoItems: List<TodoItemDto> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val globalPermissionRules: List<PermissionRule> = emptyList(),
    val themeMode: String? = null,
    val themePresetId: String? = null,
    val dynamicColorEnabled: Boolean = false,
    val fontMode: String? = null,
    val fontScale: Float = 1f,
    val fontLineHeightScale: Float = 1f,
    val keepaliveEnabled: Boolean = false,
    val liveNotificationEnabled: Boolean = false,
    val screenOnEnabled: Boolean = false,
    // null = 旧备份无此字段（或未勾选应用设置导出），恢复时不改变现有开关；
    // 只有显式携带的值才参与恢复，且关保护不静默生效（见恢复侧）。
    val screenCaptureBlocked: Boolean? = null,
    val agentSoundEnabled: Boolean = false,
    val approvalNotificationEnabled: Boolean = false,
    val autoRemoveStaleModels: Boolean = true,
    val startupSessionMode: String? = null,
    val defaultSessionMode: String? = null,
    val firstByteTimeoutSec: Int = 300,
    val streamIdleTimeoutSec: Int = 300,
    val maxNetworkRetries: Int = 6,
    val retryBaseDelaySec: Int = 1,
    val retryMaxDelaySec: Int = 10,
    val enterToSend: Boolean = false,
    val compactionThresholdPercent: Int = 90,
    val sendFileMaxSizeMb: Int = 100,
    val deleteExternalWorkspaceSessions: Boolean = false,
    val logLevel: String? = null,
    val visionProviderId: String = "",
    val visionModel: String = "",
    val compactionProviderId: String = "",
    val compactionModel: String = "",
    val syncSettings: SyncSettingsSnapshot? = null,
    val formatVersion: Int = BACKUP_FORMAT_VERSION,
    /** 是否包含 API Key / SSH 凭据 / 代理密码；仅加密备份允许为 true。 */
    val includesSecrets: Boolean = false,
    /** 是否剥离过密钥：默认导出剥离，老备份无此字段按 true 的安全语义处理。 */
    val strippedSecrets: Boolean = true,
    /** 每个模型的全量参数（窗口、单价、能力、思考档位、采样参数）。 */
    val modelParameters: List<ModelParameterDto> = emptyList(),
    /** 技能文件（全局 skills 目录，相对路径 + 文本）。 */
    val skills: List<SkillFileDto> = emptyList(),
    /** 提示词自定义覆盖（prompts.custom）。 */
    val promptFiles: List<PromptFileDto> = emptyList(),
    /** 插件配置（安装记录，启停/版本/来源）；插件包数据走 plugins/<id>/ 区段。 */
    val plugins: List<PluginConfigDto> = emptyList(),
    /** 默认模型、识图/压缩/标题/图像生成模型选择。 */
    val defaultProviderId: String = "",
    val defaultModel: String = "",
    val titleProviderId: String = "",
    val titleModel: String = "",
    val imageGenProviderId: String = "",
    val imageGenModel: String = "",
    /** 模型级思考强度记忆。 */
    val modelReasoningEfforts: List<ModelReasoningEffortDto> = emptyList(),
    /** 子代理模型档位。 */
    val subagentTiers: List<SubagentTierDto> = emptyList(),
    /** 应用级偏好（语言、安全拦截、背景透明度、推送通知、更新通道、远程参数、InstaBox 沙箱保活）。 */
    val languageTag: String? = null,
    val disableSafetyInterception: Boolean = false,
    val backgroundAlpha: Float? = null,
    val pushNotification: PushNotificationConfigDto? = null,
    val pushNotificationSecrets: Boolean = false,
    val updateAutoCheckEnabled: Boolean = true,
    val updateChannel: String = "STABLE",
    val sftpChannelLimit: Int = 3,
    val sandboxKeepaliveEnabled: Boolean = true,
    val remoteSystemStatsEnabled: Boolean = true,
    val executionMode: String? = null,
    val activeBackendId: String? = null,
    val containerConfig: ContainerConfigDto? = null,
    val proxyConfig: ProxyConfigDto? = null,
    /** 是否包含工作区文件（旧备份靠 workspaces 非空判断）。 */
    val includesWorkspaceFiles: Boolean = false,
    /** 是否包含 MCP / 授权规则 / 供应商等各段，用于还原预览的默认勾选。 */
    val includesMcpServers: Boolean = false,
    val includesPermissionRules: Boolean = false,
    val includesRemoteConnections: Boolean = false,
    val includesProviders: Boolean = false,
    val includesPlugins: Boolean = false,
    /** 全局技能禁用名单（skills.json），还原时与技能文件一起恢复。 */
    val disabledSkills: List<String> = emptyList(),
    /** 代理（子代理）定义文件，来自全局 agents 目录。 */
    val agentDefinitions: List<SkillFileDto> = emptyList(),
    /** 记忆文件（全局 memory/ *.md 与私有项目 memory/projects/<库>/ *.md，相对 memory 根）。 */
    val memoryFiles: List<NamedFileDto> = emptyList(),
    /** 是否勾选包含凭证（通用 + Git）；仅加密备份允许为 true。 */
    val includesCredentials: Boolean = false,
    val gitCredentials: List<GitCredentialDto> = emptyList(),
    val genericCredentials: List<GenericCredentialDto> = emptyList()
)

/**
 * 流式备份的元数据分片（tar 内 metadata.json）：不含聊天大表，大表走各 *.jsonl。
 * 与 [BackupSnapshot] 的元数据字段一一对应，导入时合并 jsonl 还原完整数据。
 */
@Serializable
data class BackupMetadata(
    val schemaVersion: Int,
    val appVersion: String = "",
    val createdAt: Long,
    val providers: List<ProviderDto> = emptyList(),
    val remoteConnections: List<RemoteConnectionDto> = emptyList(),
    val remoteMounts: List<RemoteMountDto> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val globalPermissionRules: List<PermissionRule> = emptyList(),
    val themeMode: String? = null,
    val themePresetId: String? = null,
    val dynamicColorEnabled: Boolean = false,
    val fontMode: String? = null,
    val fontScale: Float = 1f,
    val fontLineHeightScale: Float = 1f,
    val keepaliveEnabled: Boolean = false,
    val liveNotificationEnabled: Boolean = false,
    val screenOnEnabled: Boolean = false,
    // null = 旧备份无此字段（或未勾选应用设置导出），恢复时不改变现有开关；
    // 只有显式携带的值才参与恢复，且关保护不静默生效（见恢复侧）。
    val screenCaptureBlocked: Boolean? = null,
    val agentSoundEnabled: Boolean = false,
    val approvalNotificationEnabled: Boolean = false,
    val autoRemoveStaleModels: Boolean = true,
    val startupSessionMode: String? = null,
    val defaultSessionMode: String? = null,
    val firstByteTimeoutSec: Int = 300,
    val streamIdleTimeoutSec: Int = 300,
    val maxNetworkRetries: Int = 6,
    val retryBaseDelaySec: Int = 1,
    val retryMaxDelaySec: Int = 10,
    val enterToSend: Boolean = false,
    val compactionThresholdPercent: Int = 90,
    val sendFileMaxSizeMb: Int = 100,
    val deleteExternalWorkspaceSessions: Boolean = false,
    val logLevel: String? = null,
    val visionProviderId: String = "",
    val visionModel: String = "",
    val compactionProviderId: String = "",
    val compactionModel: String = "",
    val syncSettings: SyncSettingsSnapshot? = null,
    val formatVersion: Int = BACKUP_FORMAT_VERSION,
    val includesSecrets: Boolean = false,
    val strippedSecrets: Boolean = true,
    val modelParameters: List<ModelParameterDto> = emptyList(),
    val skills: List<SkillFileDto> = emptyList(),
    val promptFiles: List<PromptFileDto> = emptyList(),
    val plugins: List<PluginConfigDto> = emptyList(),
    val defaultProviderId: String = "",
    val defaultModel: String = "",
    val titleProviderId: String = "",
    val titleModel: String = "",
    val imageGenProviderId: String = "",
    val imageGenModel: String = "",
    val modelReasoningEfforts: List<ModelReasoningEffortDto> = emptyList(),
    val subagentTiers: List<SubagentTierDto> = emptyList(),
    val languageTag: String? = null,
    val disableSafetyInterception: Boolean = false,
    val backgroundAlpha: Float? = null,
    val pushNotification: PushNotificationConfigDto? = null,
    val pushNotificationSecrets: Boolean = false,
    val updateAutoCheckEnabled: Boolean = true,
    val updateChannel: String = "STABLE",
    val sftpChannelLimit: Int = 3,
    val sandboxKeepaliveEnabled: Boolean = true,
    val remoteSystemStatsEnabled: Boolean = true,
    val executionMode: String? = null,
    val activeBackendId: String? = null,
    val containerConfig: ContainerConfigDto? = null,
    val proxyConfig: ProxyConfigDto? = null,
    val includesWorkspaceFiles: Boolean = false,
    val includesMcpServers: Boolean = false,
    val includesPermissionRules: Boolean = false,
    val includesRemoteConnections: Boolean = false,
    val includesProviders: Boolean = false,
    val includesPlugins: Boolean = false,
    val disabledSkills: List<String> = emptyList(),
    val agentDefinitions: List<SkillFileDto> = emptyList(),
    /** 记忆文件（全局 memory/ *.md 与私有项目 memory/projects/<库>/ *.md，相对 memory 根）。 */
    val memoryFiles: List<NamedFileDto> = emptyList(),
    val workspaces: List<WorkspaceBackupMeta> = emptyList(),
    val includesAppSettings: Boolean = themeMode != null,
    /** 勾选「包含凭证」且备份加密时导出的 Git 凭据（含令牌/SSH 私钥）；未勾选时为空。旧备份可能由「包含密钥」带入。 */
    val gitCredentials: List<GitCredentialDto> = emptyList(),
    /** 勾选「包含凭证」且备份加密时导出的通用凭证（含密码/密钥）；未勾选时为空。 */
    val genericCredentials: List<GenericCredentialDto> = emptyList(),
    /** 是否勾选包含凭证；旧备份无此字段，按 gitCredentials 非空 + includesSecrets 兼容判断。 */
    val includesCredentials: Boolean = false,
    /**
     * 导出时跳过单个文件（二进制/超限/不可读配置文件、工作区不可读文件）
     * 的显式报告：备份不完整但可用，导入预览展示条数。旧备份无此字段。
     */
    val exportWarnings: List<String> = emptyList(),
    /** 导航栏风格（DEFAULT/LIQUID_GLASS/MIUI）；旧备份无此字段。 */
    val navBarStyle: String? = null,
    val extraGeneralSettings: ExtraGeneralSettingsDto? = null,
    val backupTargets: List<BackupTargetDto> = emptyList(),
    val imBridge: ImBridgeDto? = null,
    val sshHostKeys: Map<String, String> = emptyMap(),
    val sshLoginKeys: List<SshLoginKeyDto> = emptyList(),
    val autoBackup: AutoBackupDto? = null,
    val includesGroupChat: Boolean = false,
    val includesAppearanceAssets: Boolean = false,
    val includesSessionAttachments: Boolean = false,
    /** 自定义字体显示名（字体文件本体走 appearance/ 区段）。 */
    val customFontName: String? = null
)

/** 备份元数据中的一个工作区段：名称 + 备份的文件数（用于导入摘要）。 */
/** 备份中的一条 Git 凭据（仅勾选包含凭证、或旧备份勾选包含密钥时导出并随外层加密保护）。 */
@Serializable
data class GitCredentialDto(
    val id: String,
    val host: String,
    val username: String,
    val token: String = "",
    val platformId: String = "generic",
    val port: Int? = null,
    val email: String = "",
    val authType: String = "TOKEN",
    val sshPrivateKey: String = "",
    val sshPublicKey: String = "",
    val oauthRefreshToken: String = "",
    val oauthExpiresAt: Long? = null,
    val oauthClientId: String = ""
)

/** 备份中的一条通用凭证（仅 includeCredentials=true 时导出并随外层加密保护）。 */
@Serializable
data class GenericCredentialDto(
    val id: String,
    val name: String,
    val server: String = "",
    val username: String = "",
    val secret: String = "",
    val note: String = "",
    val type: String = "PASSWORD",
    val createdAt: Long = 0
)

@Serializable
data class WorkspaceBackupMeta(
    val name: String,
    val fileCount: Int,
    /** 来源环境：INTERNAL（本地容器）/ REMOTE（SSH）；旧备份为空。跨环境还原据此与当前环境对照。 */
    val sourceType: String = "",
    val sourcePath: String = ""
)

fun BackupSnapshot.toMetadata() = BackupMetadata(
    schemaVersion = schemaVersion,
    appVersion = appVersion,
    createdAt = createdAt,
    providers = providers,
    remoteConnections = remoteConnections,
    remoteMounts = remoteMounts,
    mcpServers = mcpServers,
    globalPermissionRules = globalPermissionRules,
    themeMode = themeMode,
    themePresetId = themePresetId,
    dynamicColorEnabled = dynamicColorEnabled,
    fontMode = fontMode,
    fontScale = fontScale,
    fontLineHeightScale = fontLineHeightScale,
    keepaliveEnabled = keepaliveEnabled,
    liveNotificationEnabled = liveNotificationEnabled,
    screenOnEnabled = screenOnEnabled,
    screenCaptureBlocked = screenCaptureBlocked,
    agentSoundEnabled = agentSoundEnabled,
    approvalNotificationEnabled = approvalNotificationEnabled,
    autoRemoveStaleModels = autoRemoveStaleModels,
    startupSessionMode = startupSessionMode,
    defaultSessionMode = defaultSessionMode,
    firstByteTimeoutSec = firstByteTimeoutSec,
    streamIdleTimeoutSec = streamIdleTimeoutSec,
    maxNetworkRetries = maxNetworkRetries,
    retryBaseDelaySec = retryBaseDelaySec,
    retryMaxDelaySec = retryMaxDelaySec,
    enterToSend = enterToSend,
    compactionThresholdPercent = compactionThresholdPercent,
    sendFileMaxSizeMb = sendFileMaxSizeMb,
    deleteExternalWorkspaceSessions = deleteExternalWorkspaceSessions,
    logLevel = logLevel,
    visionProviderId = visionProviderId,
    visionModel = visionModel,
    compactionProviderId = compactionProviderId,
    compactionModel = compactionModel,
    syncSettings = syncSettings,
    formatVersion = formatVersion,
    includesSecrets = includesSecrets,
    strippedSecrets = strippedSecrets,
    modelParameters = modelParameters,
    skills = skills,
    promptFiles = promptFiles,
    plugins = plugins,
    defaultProviderId = defaultProviderId,
    defaultModel = defaultModel,
    titleProviderId = titleProviderId,
    titleModel = titleModel,
    imageGenProviderId = imageGenProviderId,
    imageGenModel = imageGenModel,
    modelReasoningEfforts = modelReasoningEfforts,
    subagentTiers = subagentTiers,
    languageTag = languageTag,
    disableSafetyInterception = disableSafetyInterception,
    backgroundAlpha = backgroundAlpha,
    pushNotification = pushNotification,
    pushNotificationSecrets = pushNotificationSecrets,
    updateAutoCheckEnabled = updateAutoCheckEnabled,
    updateChannel = updateChannel,
    sftpChannelLimit = sftpChannelLimit,
    sandboxKeepaliveEnabled = sandboxKeepaliveEnabled,
    remoteSystemStatsEnabled = remoteSystemStatsEnabled,
    executionMode = executionMode,
    activeBackendId = activeBackendId,
    containerConfig = containerConfig,
    proxyConfig = proxyConfig,
    disabledSkills = disabledSkills,
    agentDefinitions = agentDefinitions,
    memoryFiles = memoryFiles,
    includesWorkspaceFiles = includesWorkspaceFiles,
    includesMcpServers = includesMcpServers,
    includesPermissionRules = includesPermissionRules,
    includesRemoteConnections = includesRemoteConnections,
    includesProviders = includesProviders,
    includesPlugins = includesPlugins,
    gitCredentials = gitCredentials,
    genericCredentials = genericCredentials,
    includesCredentials = includesCredentials
)

@Serializable
data class ProviderDto(
    val id: String,
    val name: String,
    val type: String,
    /** 默认不导出；旧备份可能含明文 key，导入时若 includesSecrets=false 则忽略。 */
    val apiKey: String = "",
    val baseUrl: String,
    val defaultModel: String,
    val models: String = "",
    val selectedModel: String = "",
    val isEnabled: Boolean = true,
    val useFullUrl: Boolean = false,
    val useResponseApi: Boolean = false,
    val useResponseWebSocket: Boolean? = null,
    /** 提供商级缓存开关；null 表示旧备份无此字段，导入时回退默认值。 */
    val anthropicCacheBreakpoints: Boolean? = null,
    val openaiChatCacheKey: Boolean? = null,
    /** 自定义面板脚本路径；null 表示旧备份无此字段，导入时回退默认值 ""。序列化名沿用历史命名以兼容旧备份。 */
    @SerialName("balanceScriptPath")
    val dashboardScriptPath: String? = null,
    /** 自定义面板刷新间隔（分钟）；null 表示旧备份无此字段，导入时回退默认值 5。序列化名沿用历史命名以兼容旧备份。 */
    @SerialName("balanceRefreshInterval")
    val dashboardRefreshInterval: Int? = null,
    /** 提供商列表排序序号；null 表示旧备份无此字段，导入时回退默认 0。 */
    val sortOrder: Int? = null,
    /** 多 Key 模式相关字段；null 表示旧备份无此字段，导入时回退默认值。 */
    val multiKeyEnabled: Boolean? = null,
    val apiKeys: String? = null,
    /** 密钥是否被剥离（默认 true）；仅加密备份且勾选「包含密钥」时为 false。 */
    val secretsStripped: Boolean = true,
    val keyRotationStrategy: String? = null,
    val keyFailoverThreshold: Int? = null,
    val keyCooldownMinutes: Int? = null,
    /** 自定义面板 (DIY) 脚本参数（JSON 编码）；null 表示旧备份无此字段，导入时回退为空。 */
    val scriptParams: String? = null,
    /** 多 Key 自动切换状态码（逗号分隔）；null 表示旧备份无此字段，导入时回退空串（即默认码表）。 */
    val keySwitchStatusCodes: String? = null,
    /** 最大并发请求数；null 表示旧备份无此字段，导入时回退为 0（不限）。 */
    val maxConcurrentRequests: Int? = null,
    /** 厂商档案 id；null 表示旧备份无此字段或未使用档案。 */
    val vendorProfileId: String? = null,
    /** 自定义请求头（JSON 编码）；null 表示旧备份无此字段或导出时剥离，还原时保留本地已有值。 */
    val customHeaders: String? = null,
    /** 提供商级代理；null 表示旧备份无此字段，还原时保留本地已有代理配置。 */
    val proxyEnabled: Boolean? = null,
    val proxyType: String? = null,
    val proxyHost: String? = null,
    val proxyPort: Int? = null,
    val proxyUsername: String? = null,
    /** 代理密码；仅包含密钥的加密备份携带，剥离时为 null，还原保留本地密码（同代理身份时）。 */
    val proxyPassword: String? = null
)

@Serializable
data class RemoteConnectionDto(
    val id: String,
    val name: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val username: String,
    val authType: String = "password",
    /** 凭据（密码或私钥路径）；默认不导出，包含密钥时写入。 */
    val authData: String = "",
    val passphrase: String? = null,
    val secretsStripped: Boolean = true,
    /** 连接列表排序序号；null 表示旧备份无此字段，导入时回退默认 0（由创建时间兜底排序）。 */
    val sortOrder: Int? = null
)

@Serializable
data class RemoteMountDto(
    val id: String,
    val connectionId: String,
    val remotePath: String,
    val localMountPath: String,
    val isActive: Boolean = false,
    val autoConnect: Boolean = true
)

@Serializable
data class ChatSessionDto(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val workspacePath: String = "",
    val mode: String = "BUILD",
    val modeBeforePlan: String? = null,
    val reasoningEffort: String = "MEDIUM",
    val fastMode: Boolean = false,
    val providerId: String? = null,
    val model: String? = null,
    val isPinned: Boolean = false,
    /** 子代理会话的父会话 id；丢了它恢复后子会话会变成一堆根会话。 */
    val parentId: String? = null,
    val subagentType: String? = null,
    val workflowId: String? = null,
    val workflowState: String? = null,
    val backendInstanceId: String? = null,
    val workspaceId: String? = null,
    val repoPath: String? = null,
    val repoOwnerSessionId: String? = null,
    /** 附加绑定仓库路径（一个对话多个仓库）；旧备份缺省为空。 */
    val extraRepoPaths: List<String> = emptyList()
)

@Serializable
data class AgentMessageDto(
    val id: String,
    val sessionId: String,
    val role: String,
    val content: String,
    val timestamp: Long,
    val toolCallsJson: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val isError: Boolean = false,
    val reasoning: String? = null,
    val signature: String? = null,
    val attachmentsJson: String? = null,
    val isCompacted: Boolean = false,
    val isContextSummary: Boolean = false,
    val isCompactionMarker: Boolean = false,
    /** Anthropic thinking / redacted_thinking 内容块的原样快照（JSON 数组文本）。 */
    val thinkingBlocksJson: String? = null,
    val isContextExcluded: Boolean = false,
    val compactedBySummaryId: String? = null,
    val ttfbMillis: Int? = null,
    val generationWindowMillis: Int? = null
)

@Serializable
data class TodoItemDto(
    val id: String,
    val sessionId: String,
    val subject: String,
    val description: String = "",
    val status: String = "PENDING",
    val priority: Int = 0,
    val order: Int = 0,
    val createdAt: Long,
    val updatedAt: Long
)
