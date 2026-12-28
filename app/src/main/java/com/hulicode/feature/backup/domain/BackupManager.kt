package com.hulicode.feature.backup.domain

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * 备份编排器：从各数据源采集快照并打包，或反向解包还原。
 *
 * 导出：按 [BackupOptions] 采集 → 流式序列化（metadata.json + 各 *.jsonl）→ tar.gz 压缩 → 口令非空则分块 AES-GCM 加密。
 * 导入：口令非空则先流式解密 → 解 tar.gz → 校验 schemaVersion → 分批合并写入各数据源。
 * 全程流式，内存峰值与数据总量解耦（只持有当前分页批次）。
 */
interface BackupManager {
    /**
     * 流式生成备份写入 [output]（调用方负责打开与关闭输出流）。
     * password 为 null 或空时不加密，输出明文 tar.gz。
     * [pluginIds] 是使用者在「选择导出数据」里勾选的插件；宿主会让这些插件写入
     * `plugins/<id>/` 区段，一并打包进归档。
     */
    suspend fun export(
        password: CharArray?,
        options: BackupOptions,
        output: OutputStream,
        pluginIds: Set<String> = emptySet(),
        onProgress: (Int) -> Unit = {}
    )

    /**
     * 导出单个会话（无密码 tar.gz）：只含该会话 + 关联消息 + todo，可由 [import] 直接还原。
     * @param output 调用方负责打开与关闭输出流
     */
    suspend fun exportSession(sessionId: String, output: OutputStream)

    /**
     * 流式解包并还原备份文件。
     * @param input 调用方负责打开与关闭输入流
     * @param password 备份未加密时传 null 或空；加密文件必须提供正确口令。
     * @param selectedWorkspaces 非 null 时只恢复这些工作区的文件（导入前由 [previewImport] 勾选）；
     *   null 表示全量恢复（备份无工作区数据或旧调用）。
     * @return 还原统计（各数据段条目数）；口令错误/格式不符/版本过高时返回失败。
     */
    suspend fun import(
        input: InputStream,
        password: CharArray?,
        selectedWorkspaces: Set<String>? = null,
        onProgress: (Int) -> Unit = {},
        /**
         * [input] 是 [prepareImport] 已用口令解密校验过的临时文件（溯源标记，
         * 只能取自 [PreparedBackupImport.wasEncrypted]）：此时 password 传 null，
         * 且含凭证/密钥不按明文备份拒绝。直接传原始文件时必须为 false，
         * 否则明文带密钥的备份可借此绕过拒绝。
         */
        alreadyDecrypted: Boolean = false
    ): Result<RestoreStats>

    /**
     * 按类别/冲突策略还原（新预览流程使用）。
     * [selected] 指定要还原的类别（null 表示备份中存在的全部类别）；[conflictPolicy] 控制已存在条目是覆盖还是合并保留。
     */
    suspend fun importSelected(
        input: InputStream,
        password: CharArray?,
        selected: Set<RestoreCategory>?,
        conflictPolicy: ConflictPolicy,
        selectedWorkspaces: Set<String>? = null,
        onProgress: (Int) -> Unit = {},
        alreadyDecrypted: Boolean = false
    ): Result<RestoreStats> = import(input, password, selectedWorkspaces, onProgress, alreadyDecrypted)

    /**
     * 自动备份：按配置导出到目标目录并清理旧文件（未启用或无目录时直接返回失败）。
     * [password] 非空时加密导出（口令由用户设置、Keystore 加密保存）；
     * 为空且未明确确认明文风险（[AutoBackupSettings.plaintextAcknowledged]）
     * 时拒绝执行，不再静默把明文备份写进 SAF 目录。
     */
    suspend fun runAutoBackup(
        settings: AutoBackupSettings,
        password: CharArray? = null,
        onProgress: (Int) -> Unit = {}
    ): Result<AutoBackupRecord>

    /**
     * 清理进程被杀残留的备份临时文件（解密明文 tar 等）：与导入/导出/
     * 自动备份共用全局互斥，正在执行备份操作时跳过。进入备份页时调用。
     */
    suspend fun cleanupStaleTemps() {}

    /**
     * 导入前预览：校验口令/格式/版本，并读出备份中包含的工作区列表（名称 + 文件数）。
     * 有工作区数据时 UI 应弹出勾选确认（直接覆盖警告）；无数据时导入无需弹窗。
     * @param input 调用方负责打开与关闭输入流
     */
    suspend fun previewImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit = {},
        alreadyDecrypted: Boolean = false
    ): Result<ImportPreview>

    /**
     * 准备经过完整解密校验的压缩包，调用方负责在预览和恢复结束后删除临时文件。
     * 返回的 [PreparedBackupImport.wasEncrypted] 是后续预览/还原的溯源标记：
     * 预解密后传 null 口令时，含凭证的加密备份不得被当明文误拒。
     */
    suspend fun prepareImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit = {}
    ): PreparedBackupImport

    /**
     * 导出「仅会话」备份包：只含聊天会话、消息与待办三表，不含设置/插件/工作区文件与插件数据区段。
     * 包格式与普通备份一致（tar.gz，口令可空时明文）；不影响普通备份的选项偏好。
     */
    suspend fun exportAllSessions(
        password: CharArray?,
        output: OutputStream,
        onProgress: (Int) -> Unit = {}
    )

    /**
     * 会话包导入预览：校验口令/格式/版本，统计包内三表条数，并解析当前导入目标
     * （当前执行后端实例 + 前台工作区；不可用时返回失败）。不写任何数据。
     */
    suspend fun previewSessionImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit = {},
        alreadyDecrypted: Boolean = false
    ): Result<SessionImportPreview>

    /**
     * 导入会话包（不经过普通还原）：只写会话/消息/待办三表，单个 Room 事务提交。
     * 副本 ID 由「chat-import:目标实例ref:源ID」派生（UUID）：同容器重复导入幂等，
     * 派生会话 ID 已存在时整组跳过（首次导入为准）；父会话缺失的孤儿会话按组过滤；
     * 会话的 workspacePath/backendInstanceId/workspaceId 重写为当前目标，repoPath/repoOwnerSessionId 清空；
     * 消息附件的 localPath 一律置空（附件不随会话包迁移）。
     */
    suspend fun importSessions(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit = {},
        alreadyDecrypted: Boolean = false
    ): Result<SessionImportResult>
}

/**
 * [BackupManager.prepareImport] 的结果：物化后的明文 tar.gz 临时文件，
 * 以及它是否由加密备份解密而来（[wasEncrypted]）。
 */
data class PreparedBackupImport(
    val file: File,
    val wasEncrypted: Boolean
)

/** 导入预览结果：备份内容摘要 + 可勾选的工作区。 */
data class ImportPreview(
    val workspaces: List<WorkspaceBackupMeta>,
    /** 格式版本与创建时间。 */
    val formatVersion: Int = BACKUP_FORMAT_VERSION,
    val schemaVersion: Int = 0,
    val appVersion: String = "",
    val createdAt: Long = 0,
    val providerCount: Int = 0,
    val modelCount: Int = 0,
    val sessionCount: Int = 0,
    val messageCount: Int = 0,
    val mcpServerCount: Int = 0,
    val remoteConnectionCount: Int = 0,
    val permissionRuleCount: Int = 0,
    val skillCount: Int = 0,
    val memoryCount: Int = 0,
    val promptFileCount: Int = 0,
    val pluginCount: Int = 0,
    val includesAppSettings: Boolean = false,
    val includesSecrets: Boolean = false,
    /** 备份中的凭证总数（通用凭证 + Git 凭据），预览时展示。 */
    val credentialCount: Int = 0,
    val gitCredentialCount: Int = 0,
    val genericCredentialCount: Int = 0,
    val includesCredentials: Boolean = false,
    /** 备份包含的类别；预览对话框按它展示并默认勾选。 */
    val availableCategories: Set<RestoreCategory> = emptySet(),
    /** 与当前配置冲突的类别（供预览提示）。 */
    val conflictingCategories: Set<RestoreCategory> = emptySet(),
    /** 高危类别（可能执行命令/放宽权限/覆盖文件）：默认不勾选，勾选后还原前二次确认。 */
    val highRiskCategories: Set<RestoreCategory> = emptySet(),
    /** 预览默认勾选（可用类别减高危）。 */
    val defaultSelectedCategories: Set<RestoreCategory> = emptySet(),
    /** tar 清单实际扫描结果（不信 metadata 自报）：插件区段数、未知条目数。 */
    val pluginEntryCount: Int = 0,
    val unknownEntryCount: Int = 0,
    /** 备份中 stdio MCP 数（还原后默认禁用）与 ALLOW 授权规则数、是否含 AUTO 权限模式。 */
    val mcpStdioCount: Int = 0,
    val allowRuleCount: Int = 0,
    val hasAutoPermissionMode: Boolean = false,
    /** 还原后无法靠回滚完全退回的类别（插件副作用/凭证注入撤销等），还原前须明确确认。 */
    val nonRollbackableCategories: Set<RestoreCategory> = emptySet(),
    /** 导出时跳过单个文件的报告条数（备份不完整），预览展示。 */
    val exportWarningCount: Int = 0,
    /** 新增数据段条数（群聊文件/外观素材/备份目标/SSH 密钥/IM 账号/附件/自动备份设置）。 */
    val groupChatCount: Int = 0,
    val appearanceAssetCount: Int = 0,
    val backupTargetCount: Int = 0,
    val sshKeyCount: Int = 0,
    val imBridgeAccountCount: Int = 0,
    val sessionAttachmentCount: Int = 0,
    val includesBackupSettings: Boolean = false
) {
    val hasWorkspaceData: Boolean get() = workspaces.isNotEmpty()
}

/** 还原类别：预览时逐项勾选。 */
enum class RestoreCategory {
    PROVIDERS,
    MODEL_PARAMETERS,
    REMOTE_CONNECTIONS,
    MCP_SERVERS,
    PERMISSION_RULES,
    SKILLS,
    MEMORY,
    PROMPTS,
    PLUGINS,
    APP_SETTINGS,
    CREDENTIALS,
    CHAT_HISTORY,
    WORKSPACE_FILES,
    GROUP_CHAT,
    APPEARANCE_ASSETS,
    BACKUP_TARGETS,
    SSH_KEYS,
    IM_BRIDGE,
    SESSION_ATTACHMENTS,
    BACKUP_SETTINGS
}

/** 与现有同名/同 id 配置冲突时的处理策略。 */
enum class ConflictPolicy {
    /** 用备份覆盖本地。 */
    OVERWRITE,
    /** 合并保留：已有的不删，只补充备份中缺失的条目。 */
    MERGE
}

/** 会话包导入预览：包内三表条数与当前导入目标（展示给用户复核）。 */
data class SessionImportPreview(
    val sessionCount: Int,
    val messageCount: Int,
    val todoCount: Int,
    val target: SessionImportTarget
)

/** 会话导入目标：当前激活执行后端实例（backendId:profile.id）+ 前台工作区。 */
data class SessionImportTarget(
    val backendId: String,
    val instanceId: String,
    val workspaceName: String,
    val workspacePath: String
)

/** 会话包导入结果：实际写入条数与被跳过/过滤的会话数。 */
data class SessionImportResult(
    val sessions: Int = 0,
    val messages: Int = 0,
    val todoItems: Int = 0,
    /** 因派生 ID 已存在而整组跳过的会话数（同容器重复导入时以首次为准）。 */
    val skippedSessions: Int = 0,
    /** 因父会话不在包内被按孤儿过滤的会话数。 */
    val filteredOrphanSessions: Int = 0
)

/** 导出数据范围选项；未勾选的段在快照中保持空值，导入时跳过。 */
data class BackupOptions(
    val providers: Boolean = true,
    val remoteConnections: Boolean = true,
    val chatHistory: Boolean = true,
    val mcpServers: Boolean = true,
    val permissionRules: Boolean = true,
    val appSettings: Boolean = true,
    val workspaceFiles: Boolean = false,
    /** 技能与子代理定义文件。 */
    val skills: Boolean = true,
    /** 记忆文件（全局 + 私有项目记忆；本地项目记忆随工作区文件备份）。 */
    val memory: Boolean = true,
    /** 提示词自定义覆盖（prompts.custom）与子代理/代理定义。 */
    val prompts: Boolean = true,
    /** 插件配置（安装记录、默认模型句柄配置）。 */
    val plugins: Boolean = true,
    /** 模型参数（自定义窗口/单价/能力/思考档位）。 */
    val modelParameters: Boolean = true,
    /** 是否包含密钥（API Key、SSH 密码/私钥口令、代理密码等）；为 true 时必须加密导出。 */
    val includeSecrets: Boolean = false,
    /** 是否包含凭证（通用凭证 + Git 凭据）；默认不勾，为 true 时必须加密导出，绝不明文进备份。 */
    val includeCredentials: Boolean = false,
    /** AI 群聊（智能体/群/消息/头像）。 */
    val groupChat: Boolean = true,
    /** 外观素材（背景图 + 自定义字体文件本体）。 */
    val appearanceAssets: Boolean = true,
    /** 网络备份目标（WebDAV/S3；密钥仅勾「包含密钥」时带）。 */
    val backupTargets: Boolean = true,
    /** SSH 主机指纹 + 登录私钥（私钥/口令仅勾「包含密钥」时带）。 */
    val sshKeys: Boolean = true,
    /** IM 桥接配置与绑定（渠道密钥仅勾「包含密钥」时带；还原后账号默认禁用）。 */
    val imBridge: Boolean = true,
    /** 会话附件文件（.hulicode/attachments）；体积不可控，默认不勾。 */
    val sessionAttachments: Boolean = false,
    /** 自动备份设置（周期/保留份数；目录授权跨设备无效不带，口令仅勾「包含密钥」时带）。 */
    val backupSettings: Boolean = true
)

/** 自动备份周期。 */
enum class AutoBackupFrequency { DAILY, WEEKLY }

/** 自动备份配置（持久化在 DataStore）。 */
data class AutoBackupSettings(
    val enabled: Boolean = false,
    val frequency: AutoBackupFrequency = AutoBackupFrequency.DAILY,
    val keepCount: Int = 7,
    /** 目标目录（SAF tree uri 字符串）；null 表示未选择。 */
    val directoryUri: String? = null,
    // 自动备份固定剥离密钥导出，故无 includeSecrets 开关；含密钥备份
    // 只能手动导出并设口令。存量 prefs 里的旧键直接忽略。
    val lastBackupAt: Long = 0,
    /** 是否已设置自动备份口令（口令本身 Keystore 加密保存，不在此模型里）。 */
    val encrypted: Boolean = false,
    /**
     * 用户是否已明确确认无口令明文自动备份的风险。存量用户升级后为
     * false：自动备份暂停并提示设置口令或确认明文，旧备份文件不动。
     */
    val plaintextAcknowledged: Boolean = false
)

/** 一次自动备份的记录（用于界面展示/清理旧文件）。 */
data class AutoBackupRecord(
    val fileName: String,
    val createdAt: Long,
    val encrypted: Boolean
)

data class RestoreStats(
    val providers: Int = 0,
    val remoteConnections: Int = 0,
    val remoteMounts: Int = 0,
    val chatSessions: Int = 0,
    val agentMessages: Int = 0,
    val todoItems: Int = 0,
    val mcpServers: Int = 0,
    val globalPermissionRules: Int = 0,
    val workspaceFiles: Int = 0,
    val modelParameters: Int = 0,
    val skills: Int = 0,
    val memoryFiles: Int = 0,
    val promptFiles: Int = 0,
    val plugins: Int = 0,
    val appSettingsRestored: Int = 0,
    /** 实际恢复的凭证数（通用 + Git），及分项。 */
    val credentials: Int = 0,
    val gitCredentials: Int = 0,
    val genericCredentials: Int = 0,
    val groupChatFiles: Int = 0,
    val appearanceAssets: Int = 0,
    val backupTargets: Int = 0,
    val sshKeys: Int = 0,
    val imBridgeAccounts: Int = 0,
    val sessionAttachments: Int = 0,
    val backupSettingsRestored: Int = 0,
    val failures: Int = 0
) {
    operator fun plus(other: RestoreStats) = RestoreStats(
        providers = providers + other.providers,
        remoteConnections = remoteConnections + other.remoteConnections,
        remoteMounts = remoteMounts + other.remoteMounts,
        chatSessions = chatSessions + other.chatSessions,
        agentMessages = agentMessages + other.agentMessages,
        todoItems = todoItems + other.todoItems,
        mcpServers = mcpServers + other.mcpServers,
        globalPermissionRules = globalPermissionRules + other.globalPermissionRules,
        workspaceFiles = workspaceFiles + other.workspaceFiles,
        modelParameters = modelParameters + other.modelParameters,
        skills = skills + other.skills,
        memoryFiles = memoryFiles + other.memoryFiles,
        promptFiles = promptFiles + other.promptFiles,
        plugins = plugins + other.plugins,
        appSettingsRestored = appSettingsRestored + other.appSettingsRestored,
        credentials = credentials + other.credentials,
        gitCredentials = gitCredentials + other.gitCredentials,
        genericCredentials = genericCredentials + other.genericCredentials,
        failures = failures + other.failures
    )
}
