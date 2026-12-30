package com.hulicode.feature.backup.data

import android.content.Context
import com.hulicode.feature.credentials.domain.CredentialInjectionRevoker
import com.hulicode.feature.credentials.domain.NoopCredentialInjectionRevoker
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import com.hulicode.feature.credentials.domain.repository.GenericCredentialRepository
import com.hulicode.feature.agent.data.local.dao.AgentMessageDao
import com.hulicode.feature.agent.data.local.dao.ChatSessionDao
import com.hulicode.feature.agent.data.local.dao.TodoItemDao
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.agent.domain.mcp.McpConfigRepository
import com.hulicode.feature.agent.domain.memory.MemoryRepository
import com.hulicode.feature.agent.domain.mcp.McpManager
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_GATE_ID
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.freeConcurrencyLimit
import com.hulicode.feature.agent.domain.provider.model.isFreeConcurrencyChannelFields
import com.hulicode.feature.agent.domain.permission.PermissionRulesRepository
import com.hulicode.feature.agent.domain.skill.SkillConfigRepository
import com.hulicode.feature.agent.data.repository.CompactionModelSettingsRepository
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ImageGenModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.agent.data.repository.SubagentTierSettingsRepository
import com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository
import com.hulicode.feature.agent.data.repository.VisionModelSettingsRepository
import com.hulicode.feature.backup.domain.AutoBackupRecord
import com.hulicode.feature.backup.domain.AutoBackupSettings
import com.hulicode.feature.backup.domain.BackupManager
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.ConflictPolicy
import com.hulicode.feature.backup.domain.ImportPreview
import com.hulicode.feature.backup.domain.PreparedBackupImport
import com.hulicode.feature.backup.domain.RestoreCategory
import com.hulicode.feature.backup.domain.RestoreStats
import com.hulicode.feature.backup.domain.SessionImportPreview
import com.hulicode.feature.backup.domain.SessionImportResult
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.execution.domain.ExecutionModeStore
import com.hulicode.feature.execution.domain.ContainerInstaller
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.runtime.PluginBackupArchiveService
import com.hulicode.feature.settings.data.local.CustomModelMetadataStore
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.settings.data.repository.AgentSoundSettingsRepository
import com.hulicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.hulicode.feature.settings.data.repository.GeneralSettingsRepository
import com.hulicode.feature.settings.data.repository.KeepaliveSettingsRepository
import com.hulicode.feature.settings.data.repository.LiveNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.ApprovalNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenCaptureSettingsRepository
import com.hulicode.feature.settings.data.repository.ScreenOnSettingsRepository
import com.hulicode.feature.settings.data.repository.LogSettingsRepository
import com.hulicode.feature.settings.data.repository.SyncSettingsRepository
import com.hulicode.feature.settings.data.repository.FontSettingsRepository
import com.hulicode.feature.settings.data.repository.ThemeSettingsRepository
import com.hulicode.feature.settings.data.repository.LanguageSettingsRepository
import com.hulicode.feature.settings.data.repository.ToolSafetySettingsRepository
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.hulicode.feature.settings.data.repository.ProxySettingsRepository
import com.hulicode.feature.workspace.data.local.dao.RemoteConnectionDao
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream

@Singleton
class BackupManagerImpl @Inject constructor(
    @param:ApplicationContext internal val context: Context,
    internal val aiProviderDao: AIProviderDao,
    internal val remoteConnectionDao: RemoteConnectionDao,
    internal val chatSessionDao: ChatSessionDao,
    internal val agentMessageDao: AgentMessageDao,
    internal val todoItemDao: TodoItemDao,
    internal val mcpConfigRepository: McpConfigRepository,
    internal val mcpManager: McpManager,
    internal val permissionRulesRepository: PermissionRulesRepository,
    internal val themeSettingsRepository: ThemeSettingsRepository,
    internal val fontSettingsRepository: FontSettingsRepository,
    internal val keepaliveSettingsRepository: KeepaliveSettingsRepository,
    internal val liveNotificationSettingsRepository: LiveNotificationSettingsRepository,
    internal val approvalNotificationSettingsRepository: ApprovalNotificationSettingsRepository,
    internal val screenOnSettingsRepository: ScreenOnSettingsRepository,
    internal val screenCaptureSettingsRepository: ScreenCaptureSettingsRepository,
    internal val agentSoundSettingsRepository: AgentSoundSettingsRepository,
    internal val generalSettingsRepository: GeneralSettingsRepository,
    internal val logSettingsRepository: LogSettingsRepository,
    internal val visionModelSettingsRepository: VisionModelSettingsRepository,
    internal val compactionModelSettingsRepository: CompactionModelSettingsRepository,
    internal val syncSettingsRepository: SyncSettingsRepository,
    internal val workspaceRepository: WorkspaceRepository,
    internal val agentDatabase: AgentDatabase,
    internal val executionBackendRegistry: ExecutionBackendRegistry,
    internal val pluginArchive: PluginBackupArchiveService,
    internal val containerInstaller: ContainerInstaller,
    internal val skillConfigRepository: SkillConfigRepository,
    internal val customModelMetadataStore: CustomModelMetadataStore,
    internal val pluginManager: PluginManager,
    internal val languageSettingsRepository: LanguageSettingsRepository,
    internal val toolSafetySettingsRepository: ToolSafetySettingsRepository,
    internal val backgroundSettingsRepository: BackgroundSettingsRepository,
    internal val pushNotificationSettingsRepository: PushNotificationSettingsRepository,
    internal val updateCheckSettingsRepository: UpdateCheckSettingsRepository,
    internal val proxySettingsRepository: ProxySettingsRepository,
    internal val containerSettings: ContainerSettings,
    internal val executionModeStore: ExecutionModeStore,
    internal val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    internal val titleModelSettingsRepository: TitleModelSettingsRepository,
    internal val imageGenModelSettingsRepository: ImageGenModelSettingsRepository,
    internal val modelReasoningEffortRepository: ModelReasoningEffortRepository,
    internal val subagentTierSettingsRepository: SubagentTierSettingsRepository,
    internal val credentialRepository: CredentialRepository,
    internal val genericCredentialRepository: GenericCredentialRepository,
    internal val credentialInjectionRevoker: CredentialInjectionRevoker =
        NoopCredentialInjectionRevoker,
    internal val memoryRepository: MemoryRepository? = null,
    // 备份恢复直写供应商 DAO，须把并发上限同步回限流器（见
    // syncConcurrencyLimitsFromDb）；默认实例只供单测手工构造，
    // Hilt 注入的是与运行时共用的单例。
    internal val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter =
        ProviderRequestConcurrencyLimiter(),
    // 跨环境备份新增依赖：默认 null 只供单测手工构造，Hilt 注入真实单例。
    internal val remoteSshConnection: com.hulicode.feature.execution.domain.RemoteSshConnection? = null,
    internal val navBarStyleRepository:
        com.hulicode.feature.settings.data.repository.NavBarStyleRepository? = null,
    internal val backupTargetDao:
        com.hulicode.feature.backup.data.local.dao.BackupTargetDao? = null,
    internal val autoBackupSettingsRepository: AutoBackupSettingsRepository? = null
) : BackupManager {

    /**
     * 按库里当前供应商全量同步并发限流权威上限。恢复/回滚直写 DAO
     * 不经 saveProvider，不同步则限流器仍按恢复前上限放行，与恢复后
     * 配置脱节。同步失败只记日志不中断恢复（下次保存供应商会修正）。
     */
    internal suspend fun syncConcurrencyLimitsFromDb() {
        runCatching {
            // 不用库里原始值直写权威上限：免费条目（含多条副本）合并到
            // 共享 gate 并压到并发上限，原始 0/256 不能绕过；其余条目
            // 按读侧口径钳到 0..1024。库里无免费条目时内置注入条目仍在，
            // 共享 gate 保持免费默认上限。
            val limits = mutableMapOf<String, Int>()
            aiProviderDao.getAllProvidersOnce().forEach { entity ->
                val freeChannel = isFreeConcurrencyChannelFields(
                    vendorProfileId = entity.vendorProfileId,
                    type = runCatching { ProviderType.valueOf(entity.type) }
                        .getOrDefault(ProviderType.OPENAI),
                    baseUrl = entity.baseUrl,
                    defaultModel = entity.defaultModel,
                    selectedModel = entity.selectedModel,
                    models = runCatching {
                        json.decodeFromString<List<String>>(entity.models)
                    }.getOrDefault(emptyList()),
                    hasUsableKey = entity.apiKey.isNotBlank() ||
                        entity.apiKeys.isNotBlank()
                )
                val gateId = if (freeChannel) FREE_PROVIDER_GATE_ID else entity.id
                val limit = if (freeChannel) {
                    freeConcurrencyLimit(entity.maxConcurrentRequests)
                } else {
                    entity.maxConcurrentRequests.coerceIn(0, 1024)
                }
                val existing = limits[gateId]
                limits[gateId] = when {
                    existing == null -> limit
                    // 免费共享 gate 多条目取最小；普通条目 id 唯一不会撞。
                    gateId == FREE_PROVIDER_GATE_ID -> minOf(existing, limit)
                    else -> limit
                }
            }
            limits.putIfAbsent(
                FREE_PROVIDER_GATE_ID, FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
            )
            requestConcurrencyLimiter.replaceAuthoritativeLimits(limits)
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            com.hulicode.core.util.FileLogger.w(
                "BackupManager", "同步并发限流上限失败", it
            )
        }
    }

    /** 还原外观素材时待登记的背景图文件（tar 阶段写入，元数据阶段登记路径）。 */
    internal var pendingRestoredBackground: File? = null

    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    internal fun currentSchemaVersion(): Int = AgentDatabase.SCHEMA_VERSION

    internal fun appVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    }.getOrDefault("")

    /**
     * 全局互斥：导入/导出/自动备份/预览/会话包共用同一把进程级锁，
     * 任意两项不得交错执行（交错会让还原快照、临时文件清理、插件
     * 区段互相踩踏）。内部流程（exportToOutput 等）不再重复取锁，
     * 自动备份内部直接调 exportToOutput 而非公开 export。
     */
    internal suspend fun <T> withBackupLock(block: suspend () -> T): T =
        OPERATION_MUTEX.withLock { block() }

    override suspend fun cleanupStaleTemps() {
        // 正在执行备份操作时跳过：残留清理不得删掉在用临时文件。
        if (!OPERATION_MUTEX.tryLock()) return
        try {
            cleanupStaleBackupTemps(force = true)
        } finally {
            OPERATION_MUTEX.unlock()
        }
    }

    override suspend fun export(
        password: CharArray?,
        options: BackupOptions,
        output: OutputStream,
        pluginIds: Set<String>,
        onProgress: (Int) -> Unit
    ) {
        withBackupLock { exportToOutput(password, options, output, pluginIds, onProgress) }
    }

    override suspend fun prepareImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit
    ): PreparedBackupImport = withBackupLock {
        PreparedBackupImport(
            file = prepareImportFile(input, password, onProgress),
            wasEncrypted = !(password == null || password.isEmpty())
        )
    }

    override suspend fun exportAllSessions(
        password: CharArray?,
        output: OutputStream,
        onProgress: (Int) -> Unit
    ) {
        withBackupLock {
            exportToOutput(password, SESSIONS_ONLY_OPTIONS, output, emptySet(), onProgress)
        }
    }

    override suspend fun previewSessionImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit,
        alreadyDecrypted: Boolean
    ): Result<SessionImportPreview> = withBackupLock {
        previewSessionImportFromStream(input, password, onProgress, alreadyDecrypted)
    }

    override suspend fun importSessions(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit,
        alreadyDecrypted: Boolean
    ): Result<SessionImportResult> = withBackupLock {
        importSessionsFromStream(input, password, onProgress, alreadyDecrypted)
    }

    override suspend fun exportSession(sessionId: String, output: OutputStream) {
        withBackupLock { exportSessionToOutput(sessionId, output) }
    }

    override suspend fun import(
        input: InputStream,
        password: CharArray?,
        selectedWorkspaces: Set<String>?,
        onProgress: (Int) -> Unit,
        alreadyDecrypted: Boolean
    ): Result<RestoreStats> = withBackupLock {
        importFromStream(
            input = input,
            password = password,
            selectedWorkspaces = selectedWorkspaces,
            onProgress = onProgress,
            alreadyDecrypted = alreadyDecrypted
        )
    }

    override suspend fun importSelected(
        input: InputStream,
        password: CharArray?,
        selected: Set<RestoreCategory>?,
        conflictPolicy: ConflictPolicy,
        selectedWorkspaces: Set<String>?,
        onProgress: (Int) -> Unit,
        alreadyDecrypted: Boolean
    ): Result<RestoreStats> = withBackupLock {
        importFromStream(
            input = input,
            password = password,
            selected = selected,
            conflictPolicy = conflictPolicy,
            selectedWorkspaces = selectedWorkspaces,
            onProgress = onProgress,
            alreadyDecrypted = alreadyDecrypted
        )
    }

    override suspend fun runAutoBackup(
        settings: AutoBackupSettings,
        password: CharArray?,
        onProgress: (Int) -> Unit
    ): Result<AutoBackupRecord> = withBackupLock {
        runAutoBackupToDirectory(settings, password, onProgress)
    }

    override suspend fun previewImport(
        input: InputStream,
        password: CharArray?,
        onProgress: (Int) -> Unit,
        alreadyDecrypted: Boolean
    ): Result<ImportPreview> = withBackupLock {
        previewImportFromStream(input, password, onProgress, alreadyDecrypted)
    }

    private fun writePluginSections(
        tar: TarArchiveOutputStream,
        sections: List<PluginBackupArchiveService.Section>
    ) {
        writePluginArchiveSections(tar, sections)
    }

    internal fun createTempFile(): File = File.createTempFile("backup", ".tmp", context.cacheDir)

    /**
     * 安全删除临时文件：明文/解密临时文件删除前先覆写一遍再删，
     * 降低进程被杀/取证恢复残留内容的概率。目录递归同理（还原 journal）。
     */
    internal fun deleteTempSecurely(file: File) {
        com.hulicode.feature.backup.domain.BackupTempFiles.secureDelete(file)
    }

    internal companion object {
        const val TAG = "BackupManager"
        const val PAGE_SIZE = 500

        /** 备份操作全局互斥（进程级，Worker 与界面共用）。 */
        val OPERATION_MUTEX = Mutex()

        /** 「仅会话导出」的数据范围：只开聊天记录，其余段显式关闭，不影响普通备份偏好。 */
        val SESSIONS_ONLY_OPTIONS = BackupOptions(
            providers = false,
            remoteConnections = false,
            chatHistory = true,
            mcpServers = false,
            permissionRules = false,
            appSettings = false,
            workspaceFiles = false,
            skills = false,
            memory = false,
            prompts = false,
            plugins = false,
            modelParameters = false,
            groupChat = false,
            appearanceAssets = false,
            backupTargets = false,
            sshKeys = false,
            imBridge = false,
            sessionAttachments = false,
            backupSettings = false
        )

        const val FILE_METADATA = "metadata.json"
        const val SKILLS_DIR = "skills"
        const val MEMORY_DIR = "memory"
        const val AGENTS_DIR = "agents"
        const val PROMPTS_CUSTOM_DIR = "prompts.custom"
        const val FILE_SESSIONS = "chatSessions.jsonl"
        const val FILE_MESSAGES = "messages.jsonl"
        const val FILE_TODOS = "todoItems.jsonl"
        const val FILE_LEGACY_SNAPSHOT = "snapshot.json"
        const val WORKSPACE_PREFIX = "workspaces/"
        const val PLUGIN_PREFIX = "plugins/"
        const val GROUPCHAT_PREFIX = "groupchat/"
        const val APPEARANCE_PREFIX = "appearance/"
        const val SSHKEYS_PREFIX = "sshkeys/"
        const val ATTACHMENTS_PREFIX = "attachments/"
        const val MAX_PLUGIN_FILE_BYTES = 8L * 1024 * 1024
        const val MAX_PLUGIN_TOTAL_BYTES = 64L * 1024 * 1024
    }
}
