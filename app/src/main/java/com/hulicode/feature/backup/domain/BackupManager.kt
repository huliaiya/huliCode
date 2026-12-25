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
        onProgress: (Int) -> Unit = {}
    ): Result<RestoreStats>

    /**
     * 导入前预览：校验口令/格式/版本，并读出备份中包含的工作区列表（名称 + 文件数）。
     * 有工作区数据时 UI 应弹出勾选确认（直接覆盖警告）；无数据时导入无需弹窗。
     * @param input 调用方负责打开与关闭输入流
     */
    suspend fun previewImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit = {}
    ): Result<ImportPreview>

    /** 准备经过完整解密校验的压缩包，调用方负责在预览和恢复结束后删除临时文件。 */
    suspend fun prepareImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit = {}
    ): File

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
        onProgress: (Int) -> Unit = {}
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
        onProgress: (Int) -> Unit = {}
    ): Result<SessionImportResult>
}

/** 导入预览结果：备份中的工作区列表（供勾选）。 */
data class ImportPreview(
    val workspaces: List<WorkspaceBackupMeta>
) {
    val hasWorkspaceData: Boolean get() = workspaces.isNotEmpty()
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
    val workspaceFiles: Boolean = false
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
    val workspaceFiles: Int = 0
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
        workspaceFiles = workspaceFiles + other.workspaceFiles
    )
}
