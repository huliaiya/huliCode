package com.hulicode.feature.backup.data

import com.hulicode.R
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.rethrowIfFatalOrCancellation
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.execution.domain.ExecutionBackendRegistry
import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.permission.PermissionRule
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.skill.SkillScope
import com.hulicode.feature.backup.domain.AgentMessageDto
import com.hulicode.feature.backup.domain.BackupCorruptedException
import com.hulicode.feature.backup.domain.BackupDecryptionException
import com.hulicode.feature.backup.domain.BackupImportException
import com.hulicode.feature.backup.domain.BackupMetadata
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.BackupNotBackupException
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.RollbackReport
import com.hulicode.feature.backup.domain.BackupTarScan
import com.hulicode.feature.backup.domain.BackupUnsupportedVersionException
import com.hulicode.feature.backup.domain.BackupWrongPasswordException
import com.hulicode.feature.backup.domain.BackupSnapshot
import com.hulicode.feature.backup.domain.ChatSessionDto
import com.hulicode.feature.backup.domain.ConflictPolicy
import com.hulicode.feature.backup.domain.ImportPreview
import com.hulicode.feature.backup.domain.RestoreCategory
import com.hulicode.feature.backup.domain.RestoreStats
import com.hulicode.feature.backup.domain.TodoItemDto
import com.hulicode.feature.backup.domain.WorkspaceBackupMeta
import com.hulicode.feature.backup.domain.toMetadata
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.agent.data.local.entity.TodoItemEntity
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
import com.hulicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.hulicode.feature.workspace.data.local.entity.RemoteMountEntity
import com.hulicode.feature.workspace.domain.repository.WorkspaceRepository
import com.hulicode.feature.workspace.domain.uniqueName
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.core.workspace.model.WorkspaceRef
import com.hulicode.core.workspace.model.WorkspaceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_LEGACY_SNAPSHOT
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_MESSAGES
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_METADATA
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_SESSIONS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_TODOS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PAGE_SIZE
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PLUGIN_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.GROUPCHAT_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.APPEARANCE_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.SSHKEYS_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.ATTACHMENTS_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.TAG
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.WORKSPACE_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.AGENTS_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PROMPTS_CUSTOM_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.SKILLS_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.MEMORY_DIR

internal suspend fun BackupManagerImpl.importFromStream(
    input: InputStream,
    password: CharArray?,
    selected: Set<RestoreCategory>? = null,
    conflictPolicy: ConflictPolicy = ConflictPolicy.OVERWRITE,
    selectedWorkspaces: Set<String>? = null,
    onProgress: (Int) -> Unit = {},
    alreadyDecrypted: Boolean = false
): Result<RestoreStats> {
    // alreadyDecrypted 是 prepareImport 的溯源标记：输入已是解密后的明文 tar，
    // 不得再按「明文带凭证」误拒；与口令同时给出属调用错误，直接拒绝防绕过。
    require(!alreadyDecrypted || (password == null || password.isEmpty())) {
        "alreadyDecrypted 与口令不能同时提供"
    }
    val pw = password?.takeIf { it.isNotEmpty() }
    return withContext(Dispatchers.IO) {
        onProgress(0)
        FileLogger.i(TAG, "导入备份开始（${if (pw != null) "加密" else "明文"}${selected?.let { "，类别=${it.size}个" } ?: "，全量"}）")
        // 先物化（解密）到临时文件做两遍处理：第一遍扫描 tar 清单 + 校验 metadata，
        // 明文带凭证/密钥、总量超限、格式不符都在写任何数据前拒绝；第二遍才还原。
        var prepared: File? = null
        val outcome = runCatching {
            val (file, wasEncrypted) = prepareImportFile(input, pw)
            prepared = file
            val (meta, scan) = scanAndParseMetadata(file)
            // 明文带密钥拦截按文件实际是否加密判定：明文备份填了口令也不能绕过。
            if (!wasEncrypted && !alreadyDecrypted &&
                (BackupSecurity.plaintextSecretsPresent(meta) ||
                    scan.sensitiveWorkspaceFiles > 0)
            ) {
                throw BackupImportException(
                    context.getString(R.string.backup_plaintext_credentials_rejected)
                )
            }
            FileLogger.i(
                TAG,
                "备份清单扫描完成：条目=${scan.entryCount} 总量=${scan.totalBytes} " +
                    "工作区=${scan.workspaceFiles.size} 插件区段=${scan.pluginIds.size} 未知条目=${scan.unknownEntries}"
            )
            // 回滚日志：聊天三表与工作区文件在覆盖前记录原状，失败时一并退回
            // （此前回滚不覆盖聊天/工作区，半成品还原会残留）。
            // 配置目录快照也落盘到日志目录（流式复制，不占内存）。
            val journal = RestoreJournal(
                File(context.cacheDir, "restore-journal-${System.nanoTime()}").apply { mkdirs() }
            )
            var snapshot: RollbackSnapshot? = null
            try {
                // 还原凭证前先撤销通用凭证的容器 env 注入：批准是针对旧值，
                // 不撤销则仓储变更自动刷新会把还原的新密钥直接写进绑定目录。
                // 还原失败回滚后同样保持撤销，用户重新批准 use 才再注入。
                if (selected == null || RestoreCategory.CREDENTIALS in selected) {
                    runCatching { credentialInjectionRevoker.revokeCredentialInjection() }
                        .onFailure {
                            FileLogger.w(TAG, "还原前撤销凭证注入失败: ${it.message}")
                        }
                }
                snapshot = captureRollbackSnapshot(journal.dir)
                openTar(file.inputStream(), null).use { source ->
                    // 把第一遍预扫描解析出的 metadata 传给第二遍：metadata
                    // 不在 tar 首位时，会话/工作区条目也不再以 metadata=null
                    // 处理（跨环境重映射、工作区解析不依赖条目顺序）。
                    // 旧格式 snapshot 仍走 restoreFromTar 内的整包校验路径。
                    restoreFromTar(
                        source.tar, selected, conflictPolicy, selectedWorkspaces,
                        onProgress, journal,
                        knownMetadata = if (scan.hasLegacySnapshot) null else meta
                    )
                }
            } catch (e: Throwable) {
                val captured = snapshot
                if (captured != null) {
                    // 取消/Error 时回滚也必须跑完（部分还原比取消更糟），
                    // 故 NonCancellable 执行回滚，随后仍原样上抛 e。
                    val rolled = withContext(kotlinx.coroutines.NonCancellable) {
                        rollbackRestore(captured, journal)
                    }
                    FileLogger.e(TAG, "导入失败，回滚结果：$rolled", e)
                    // 部分/失败回滚必须让用户看见，不能只写日志静默残留。
                    if ("部分回滚" in rolled || "回滚失败" in rolled) {
                        throw BackupImportException(
                            "${e.message ?: "导入失败"}；已尝试回滚但未完全退回：$rolled",
                            e
                        )
                    }
                }
                throw e
            } finally {
                runCatching { deleteTempSecurely(journal.dir) }
            }
        }
        prepared?.let { deleteTempSecurely(it) }
        outcome.onSuccess {
            onProgress(100)
            FileLogger.i(TAG, "导入备份完成：$it")
        }
        outcome.recoverCatching { e -> mapImportError(e, pw) }
    }
}

/**
 * 扫描已物化的 tar.gz：返回解析后的 metadata（旧格式 snapshot 转 metadata）与清单扫描结果。
 * 缺 metadata/snapshot、版本过高、格式不符、超限都在此抛错，调用方尚未写任何数据。
 */
internal fun BackupManagerImpl.scanAndParseMetadata(file: File): Pair<BackupMetadata, BackupTarScan> {
    var metadata: BackupMetadata? = null
    val scan = openTar(file.inputStream(), null).use { source ->
        scanTarEntries(source.tar) { name, bytes ->
            val parsed = if (name == FILE_LEGACY_SNAPSHOT) {
                val snapshot = json.decodeFromString(BackupSnapshot.serializer(), String(bytes, Charsets.UTF_8))
                checkVersion(snapshot.schemaVersion)
                checkFormat(snapshot.toMetadata())
                checkLegacyChatLimits(snapshot)
                snapshot.toMetadata()
            } else {
                val meta = json.decodeFromString(BackupMetadata.serializer(), String(bytes, Charsets.UTF_8))
                checkVersion(meta.schemaVersion)
                checkFormat(meta)
                meta
            }
            metadata = parsed
        }.first
    }
    checkLegacyScanShape(scan)
    val meta = metadata ?: throw BackupNotBackupException()
    return meta to scan
}

/**
 * 配置目录回滚快照：[copies] 是落盘副本（相对路径 → 副本文件），
 * [existingPaths] 是还原前已存在的全部条目（含未捕获内容的超限文件与符号链接）。
 * 回滚只删除还原新增的条目，绝不删除未捕获内容的既有配置。
 */
internal data class ConfigDirSnapshot(
    val copies: Map<String, File> = emptyMap(),
    val existingPaths: Set<String> = emptySet(),
    /**
     * 既有普通文件但内容未捕获（超副本总量/文件数上限或复制失败）：
     * 还原若覆盖它们，回滚退不回原内容，报告须明示部分回滚，
     * 不能静默报整段成功。符号链接不计（回滚保留链接本身）。
     */
    val uncapturedPaths: Set<String> = emptySet()
)

/** 还原前的回滚快照：数据库表与配置目录的高风险状态，失败时整体退回。 */
internal data class RollbackSnapshot(
    val providers: List<AIProviderEntity>,
    val remoteConnections: List<RemoteConnectionEntity>,
    val remoteMounts: List<RemoteMountEntity>,
    val mcpServers: List<McpServerConfig>,
    val permissionRules: List<PermissionRule>,
    val modelParameters: Map<String, ModelMetadata>,
    val skillsFiles: ConfigDirSnapshot,
    val promptFiles: ConfigDirSnapshot,
    val agentFiles: ConfigDirSnapshot,
    val memoryFiles: ConfigDirSnapshot = ConfigDirSnapshot(),
    val gitCredentials: List<com.hulicode.feature.credentials.domain.model.GitCredential> = emptyList(),
    val genericCredentials: List<com.hulicode.feature.credentials.domain.model.GenericCredential> = emptyList(),
    /** 应用设置段快照（主题/字体/模式/同步等 restoreMeta 实际会改的字段）。 */
    val appSettingsMeta: BackupMetadata? = null,
    val disabledSkills: Set<String> = emptySet(),
    val pluginEnabled: Map<String, Boolean> = emptyMap(),
    /** 还原前已有的容器 profile id：回滚删除还原新增的 profile。 */
    val containerProfileIds: Set<String> = emptySet(),
    /** extra 段文件目录快照（群聊/外观素材/SSH 私钥）：目录名 → 快照。 */
    val extraDirs: Map<String, ConfigDirSnapshot> = emptyMap(),
    /** extra 段 prefs 全量快照（SSH 指纹/登录密钥索引/IM 桥接）。 */
    val extraPrefs: Map<String, Map<String, Any?>> = emptyMap(),
    /** extra 段备份目标快照；null=无 DAO 不回滚该段。 */
    val backupTargets: List<com.hulicode.feature.backup.data.local.entity.BackupTargetEntity>? = null,
    /** extra 段自动备份设置快照（含口令，内存持有、回滚后即弃）。 */
    val autoBackupSettings: com.hulicode.feature.backup.domain.AutoBackupSettings? = null,
    val autoBackupPassword: CharArray? = null
)

internal suspend fun BackupManagerImpl.captureRollbackSnapshot(journalDir: File): RollbackSnapshot = RollbackSnapshot(
    providers = aiProviderDao.getAllProvidersOnce(),
    remoteConnections = remoteConnectionDao.getAllConnectionsOnce(),
    remoteMounts = remoteConnectionDao.getAllMountsOnce(),
    mcpServers = mcpConfigRepository.getGlobalServers(),
    permissionRules = permissionRulesRepository.getGlobalRulesOnce(),
    modelParameters = customModelMetadataStore.all(),
    skillsFiles = captureConfigDir(
        com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, SKILLS_DIR), File(journalDir, "config-skills")
    ),
    promptFiles = captureConfigDir(
        com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR), File(journalDir, "config-prompts")
    ),
    agentFiles = captureConfigDir(
        com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, AGENTS_DIR), File(journalDir, "config-agents")
    ),
    memoryFiles = captureConfigDir(
        com.hulicode.core.security.HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, MEMORY_DIR), File(journalDir, "config-memory")
    ),
    gitCredentials = credentialRepository.getAll().first(),
    genericCredentials = genericCredentialRepository.getAll().first(),
    appSettingsMeta = runCatching {
        buildMetadata(
            BackupOptions(
                providers = false, remoteConnections = false, chatHistory = false,
                mcpServers = false, permissionRules = false, appSettings = true,
                skills = false, memory = false, prompts = false, plugins = false,
                modelParameters = false, includeSecrets = true
            )
        )
    }.getOrNull(),
    disabledSkills = skillConfigRepository.disabledNames(),
    pluginEnabled = pluginManager.plugins.value.associate { it.id to it.record.enabled },
    containerProfileIds = runCatchingNonFatal {
        containerSettings.customProfilesFlow.first().map { it.id }.toSet()
    }.getOrDefault(emptySet()),
    // extra 段（群聊/外观/SSH/IM/备份目标/自动备份）此前不在回滚
    // 快照内：后段失败报已回滚、extra 却静默部分还原，恶意包可借
    // 后段失败只植入 extra 段。还原前一并捕获。
    extraDirs = EXTRA_ROLLBACK_DIRS.associateWith { name ->
        captureConfigDir(File(context.filesDir, name), File(journalDir, "extra-$name"))
    },
    extraPrefs = EXTRA_ROLLBACK_PREFS.associateWith { name ->
        runCatching {
            context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
                .all.toMap()
        }.getOrDefault(emptyMap())
    },
    backupTargets = backupTargetDao?.let { dao ->
        runCatchingNonFatal { dao.getAll().first() }.getOrNull()
    },
    autoBackupSettings = autoBackupSettingsRepository?.let { repo ->
        runCatchingNonFatal { repo.settings.first() }.getOrNull()
    },
    autoBackupPassword = autoBackupSettingsRepository?.let { repo ->
        runCatching { repo.loadPassword() }.getOrNull()
    }
)

/** extra 段回滚覆盖的文件目录（filesDir 下相对名）。 */
internal val EXTRA_ROLLBACK_DIRS = listOf("group_chat", "backgrounds", "fonts", "ssh_keys")

/** extra 段回滚覆盖的 prefs 名。 */
internal val EXTRA_ROLLBACK_PREFS = listOf("ssh_host_keys", "ssh_login_keys", "im_bridge_prefs")

/**
 * 还原回滚日志：覆盖聊天行/工作区文件前记录原状（首次触及为准）。
 * 聊天行存原实体（null=还原新增，失败时删除）；工作区文件把原文件复制到
 * [dir]（null=原本不存在，失败时删除还原写入的文件）。插件区段写的是
 * 暂存目录、由插件在 finishImport 自行写回真实路径，其副作用无法通用回滚。
 */
internal class RestoreJournal(val dir: File) {
    val priorSessions = mutableMapOf<String, ChatSessionEntity?>()
    val priorMessages = mutableMapOf<String, AgentMessageEntity?>()
    val priorTodos = mutableMapOf<String, TodoItemEntity?>()
    val workspaceFiles = mutableMapOf<String, File?>()
    /** 远程工作区文件回滚记录：远程绝对路径 -> 本地副本（null=原本不存在）。 */
    val remoteWorkspaceFiles = mutableMapOf<String, File?>()
    private var counter = 0

    fun recordWorkspaceFile(target: File): Boolean {
        val key = target.absolutePath
        if (key in workspaceFiles) return true
        when {
            target.isFile && !java.nio.file.Files.isSymbolicLink(target.toPath()) -> {
                val copy = File(dir, "ws-${counter++}")
                runCatching {
                    target.inputStream().use { input ->
                        FileOutputStream(copy).use { output -> input.copyTo(output) }
                    }
                }.onSuccess { workspaceFiles[key] = copy }
                    .onFailure { secureDeleteTemp(copy) }
                return key in workspaceFiles
            }
            !target.exists() && !java.nio.file.Files.isSymbolicLink(target.toPath()) -> {
                workspaceFiles[key] = null
                return true
            }
            else -> return false
        }
    }
}

internal suspend fun BackupManagerImpl.recordPriorSessions(
    journal: RestoreJournal?,
    ids: List<String>
) {
    if (journal == null) return
    val fresh = ids.distinct().filter { it !in journal.priorSessions }
    if (fresh.isEmpty()) return
    val existing = fresh.chunked(500).flatMap { chatSessionDao.getByIds(it) }
        .associateBy { it.id }
    fresh.forEach { journal.priorSessions[it] = existing[it] }
}

internal suspend fun BackupManagerImpl.recordPriorMessages(
    journal: RestoreJournal?,
    ids: List<String>
) {
    if (journal == null) return
    val fresh = ids.distinct().filter { it !in journal.priorMessages }
    if (fresh.isEmpty()) return
    val existing = fresh.chunked(500).flatMap { agentMessageDao.getByIds(it) }
        .associateBy { it.id }
    fresh.forEach { journal.priorMessages[it] = existing[it] }
}

internal suspend fun BackupManagerImpl.recordPriorTodos(
    journal: RestoreJournal?,
    ids: List<String>
) {
    if (journal == null) return
    val fresh = ids.distinct().filter { it !in journal.priorTodos }
    if (fresh.isEmpty()) return
    val existing = fresh.chunked(500).flatMap { todoItemDao.getByIds(it) }
        .associateBy { it.id }
    fresh.forEach { journal.priorTodos[it] = existing[it] }
}

internal suspend fun BackupManagerImpl.rollbackRestore(
    snapshot: RollbackSnapshot,
    journal: RestoreJournal? = null
): String {
    // 只记录真正退回成功的段：任一步失败都如实列入报告，不高报「已回滚」。
    // 每段独立执行：一段失败绝不中断其余段，否则凭证/MCP/设置等残留状态
    // 会留在还原后的半成品里继续生效。
    val report = RollbackReport()
    var sectionFailures = 0
    suspend fun rollbackSection(name: String, block: suspend () -> Unit) {
        sectionFailures = 0
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e.rethrowIfFatalOrCancellation()
            sectionFailures++
            FileLogger.e(TAG, "回滚段失败：$name", e)
        }
        report.record(name, sectionFailures == 0)
    }
    rollbackSection("供应商") {
        // 先删还原新增的供应商/连接/挂载，再写回快照（覆盖过的恢复原值）；
        // 只删快照 id 会把恶意备份新增的供应商留在库里继续外发。
        val providerSnapshotIds = snapshot.providers.map { it.id }.toSet()
        val addedProviders = aiProviderDao.getAllProvidersOnce()
            .map { it.id }.filter { it !in providerSnapshotIds }
        if (addedProviders.isNotEmpty()) aiProviderDao.deleteProviders(addedProviders)
        aiProviderDao.insertAllProviders(snapshot.providers)
        // 回滚后并发上限回到快照口径，不留恢复写入的权威值。
        syncConcurrencyLimitsFromDb()
    }
    rollbackSection("远程连接") {
        val connectionSnapshotIds = snapshot.remoteConnections.map { it.id }.toSet()
        remoteConnectionDao.getAllConnectionsOnce()
            .filter { it.id !in connectionSnapshotIds }
            .forEach {
                runCatching { remoteConnectionDao.deleteConnection(it) }
                    .onFailure { sectionFailures++ }
            }
        remoteConnectionDao.insertAllConnections(snapshot.remoteConnections)
        val mountSnapshotIds = snapshot.remoteMounts.map { it.id }.toSet()
        remoteConnectionDao.getAllMountsOnce()
            .filter { it.id !in mountSnapshotIds }
            .forEach {
                runCatching { remoteConnectionDao.deleteMount(it) }
                    .onFailure { sectionFailures++ }
            }
        remoteConnectionDao.insertAllMounts(snapshot.remoteMounts)
    }
    rollbackSection("MCP") {
        check(mcpConfigRepository.setGlobalServers(snapshot.mcpServers)) {
            "MCP 配置无法解析，回滚写入被拒绝"
        }
        mcpManager.reload()
    }
    rollbackSection("授权规则") {
        permissionRulesRepository.setGlobalRules(snapshot.permissionRules)
    }
    rollbackSection("模型参数") {
        // 模型参数：删还原新增的键，再写回快照。
        customModelMetadataStore.all().keys
            .filter { it !in snapshot.modelParameters.keys }
            .forEach { key ->
                val parts = key.split(":", limit = 2)
                runCatching { customModelMetadataStore.remove(parts[0], parts.getOrNull(1) ?: "") }
                    .onFailure { sectionFailures++ }
            }
        snapshot.modelParameters.forEach { (key, metadata) ->
            val parts = key.split(":", limit = 2)
            runCatching {
                customModelMetadataStore.put(parts[0], parts.getOrNull(1) ?: "", metadata)
            }.onFailure { sectionFailures++ }
        }
    }
    rollbackSection("技能/提示词/子代理文件") {
        sectionFailures += restoreConfigDir(
            com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, SKILLS_DIR), snapshot.skillsFiles
        )
        sectionFailures += restoreConfigDir(
            com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR), snapshot.promptFiles
        )
        sectionFailures += restoreConfigDir(
            com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, AGENTS_DIR), snapshot.agentFiles
        )
        sectionFailures += restoreConfigDir(
            com.hulicode.core.security.HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, MEMORY_DIR), snapshot.memoryFiles
        )
        memoryRepository?.notifyExternalChange()
    }
    rollbackSection("凭证") {
        // 凭证回滚：删掉还原新增的、写回快照原有（覆盖过的恢复原值）。
        val gitSnapshotIds = snapshot.gitCredentials.map { it.id }.toSet()
        credentialRepository.getAll().first()
            .filter { it.id !in gitSnapshotIds }
            .forEach {
                runCatching { credentialRepository.delete(it.id) }
                    .onFailure { sectionFailures++ }
            }
        snapshot.gitCredentials.forEach {
            runCatching { credentialRepository.save(it) }.onFailure { sectionFailures++ }
        }
        val genericSnapshotIds = snapshot.genericCredentials.map { it.id }.toSet()
        genericCredentialRepository.getAll().first()
            .filter { it.id !in genericSnapshotIds }
            .forEach {
                runCatching { genericCredentialRepository.delete(it.id) }
                    .onFailure { sectionFailures++ }
            }
        snapshot.genericCredentials.forEach {
            runCatching { genericCredentialRepository.save(it) }.onFailure { sectionFailures++ }
        }
        // 回滚写回的通用凭证不得借旧注入自动进容器 env（还原前已撤销，
        // 这里再兜底撤销一次，防回滚期间有新批准注入）。
        runCatching { credentialInjectionRevoker.revokeCredentialInjection() }
            .onFailure { sectionFailures++ }
    }
    snapshot.appSettingsMeta?.let { meta ->
        rollbackSection("应用设置") {
            restoreMeta(meta, selected = setOf(RestoreCategory.APP_SETTINGS))
            // 删除还原新增的容器 profile：只写回快照设置不会移除新增
            // profile，其 extraArgs/extraBindings 会继续生效。
            containerSettings.customProfilesFlow.first()
                .filter { it.id !in snapshot.containerProfileIds }
                .forEach { profile ->
                    runCatching { containerSettings.deleteCustomProfile(profile.id) }
                        .onFailure { sectionFailures++ }
                }
        }
    }
    rollbackSection("extra段(群聊/外观/SSH/IM/备份目标/自动备份)") {
        snapshot.extraDirs.forEach { (name, dirSnapshot) ->
            sectionFailures += restoreConfigDir(File(context.filesDir, name), dirSnapshot)
        }
        snapshot.extraPrefs.forEach { (name, values) ->
            runCatching {
                val prefs = context.getSharedPreferences(
                    name, android.content.Context.MODE_PRIVATE
                )
                val editor = prefs.edit().clear()
                values.forEach { (key, value) ->
                    when (value) {
                        is String -> editor.putString(key, value)
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                        is Set<*> -> editor.putStringSet(
                            key, value.filterIsInstance<String>().toSet()
                        )
                        null -> Unit
                        else -> sectionFailures++
                    }
                }
                check(editor.commit()) { "extra prefs 回滚写入失败: $name" }
            }.onFailure { sectionFailures++ }
        }
        val dao = backupTargetDao
        val targetSnapshot = snapshot.backupTargets
        if (dao != null && targetSnapshot != null) {
            val snapshotIds = targetSnapshot.map { it.id }.toSet()
            dao.getAll().first().filter { it.id !in snapshotIds }.forEach {
                runCatching { dao.deleteById(it.id) }.onFailure { sectionFailures++ }
            }
            targetSnapshot.forEach {
                runCatching { dao.upsert(it) }.onFailure { sectionFailures++ }
            }
        }
        val autoRepo = autoBackupSettingsRepository
        val autoSnapshot = snapshot.autoBackupSettings
        if (autoRepo != null && autoSnapshot != null) {
            runCatching {
                val pw = snapshot.autoBackupPassword
                if (pw == null) autoRepo.clearPassword() else autoRepo.savePassword(pw)
                autoRepo.save(autoSnapshot)
            }.onFailure { sectionFailures++ }
        }
        // 导航栏风格/通用设置 extra 键随 appSettingsMeta 写回。
        snapshot.appSettingsMeta?.let { meta ->
            val counts = restoreExtraSectionsMeta(
                meta, setOf(RestoreCategory.APP_SETTINGS), ConflictPolicy.OVERWRITE
            )
            sectionFailures += counts.failures
        }
        pendingRestoredBackground = null
    }
    rollbackSection("技能禁用/插件启停") {
        // 禁用技能名单回滚：还原新增的禁用解除、快照原有的恢复禁用。
        val currentDisabled = skillConfigRepository.disabledNames()
        (currentDisabled - snapshot.disabledSkills).forEach {
            runCatching { skillConfigRepository.setDisabled(it, false, SkillScope.GLOBAL) }
                .onFailure { sectionFailures++ }
        }
        snapshot.disabledSkills.forEach {
            runCatching { skillConfigRepository.setDisabled(it, true, SkillScope.GLOBAL) }
                .onFailure { sectionFailures++ }
        }
        snapshot.pluginEnabled.forEach { (id, enabled) ->
            val current = pluginManager.plugins.value.firstOrNull { it.id == id }
            if (current != null && current.record.enabled != enabled) {
                runCatching { pluginManager.setEnabled(id, enabled) }
                    .onFailure { sectionFailures++ }
            }
        }
    }
    // 未捕获文件明示部分回滚：超 256MB/文件数上限未复制的既有文件
    // 若已被还原覆盖，原内容退不回来，整段成功会掩盖残留。
    val uncapturedByDir = listOf(
        "技能" to snapshot.skillsFiles,
        "提示词" to snapshot.promptFiles,
        "子代理" to snapshot.agentFiles,
        "记忆" to snapshot.memoryFiles
    ) + snapshot.extraDirs.map { (name, dirSnapshot) -> name to dirSnapshot }
    uncapturedByDir.forEach { (name, dirSnapshot) ->
        if (dirSnapshot.uncapturedPaths.isNotEmpty()) {
            report.recordPartial(
                "$name 目录 ${dirSnapshot.uncapturedPaths.size} 个既有文件还原前未捕获" +
                    "（超回滚副本上限 256MB/文件数或复制失败，如 " +
                    "${dirSnapshot.uncapturedPaths.take(3).joinToString("、")}），" +
                    "若已被还原覆盖则原内容无法退回"
            )
        }
    }
    // 日志回滚独立执行：前段任一步失败也不能阻断聊天/工作区退回。
    runCatching {
        if (journal != null) {
            // 聊天三表：删还原新增行、写回被覆盖的原行。
            var chatFailures = 0
            journal.priorMessages.filterValues { it == null }.keys.chunked(500).forEach { chunk ->
                runCatching { agentMessageDao.deleteByIds(chunk) }.onFailure { chatFailures++ }
            }
            journal.priorMessages.values.filterNotNull().chunked(500).forEach { chunk ->
                runCatching { agentMessageDao.insertAll(chunk) }.onFailure { chatFailures++ }
            }
            journal.priorTodos.filterValues { it == null }.keys.chunked(500).forEach { chunk ->
                runCatching { todoItemDao.deleteByIds(chunk) }.onFailure { chatFailures++ }
            }
            journal.priorTodos.values.filterNotNull().chunked(500).forEach { chunk ->
                runCatching { todoItemDao.upsertAll(chunk) }.onFailure { chatFailures++ }
            }
            journal.priorSessions.filterValues { it == null }.keys.chunked(500).forEach { chunk ->
                runCatching { chatSessionDao.deleteByIds(chunk) }.onFailure { chatFailures++ }
            }
            journal.priorSessions.values.filterNotNull().chunked(500).forEach { chunk ->
                runCatching { chatSessionDao.upsertAll(chunk) }.onFailure { chatFailures++ }
            }
            if (journal.priorSessions.isNotEmpty() || journal.priorMessages.isNotEmpty() ||
                journal.priorTodos.isNotEmpty()
            ) report.record("聊天记录", chatFailures == 0)
            var workspaceFailures = 0
            // 工作区文件：删还原新增文件、写回原文件内容（流式复制+rename）。
            journal.workspaceFiles.forEach { (path, backup) ->
                runCatching {
                    val target = File(path)
                    if (backup == null) {
                        if ((target.isFile || java.nio.file.Files.isSymbolicLink(target.toPath())) &&
                            !target.delete()
                        ) {
                            workspaceFailures++
                        }
                    } else if (backup.isFile) {
                        val parent = target.parentFile ?: return@runCatching
                        parent.mkdirs()
                        val tmp = File.createTempFile(".hulicode-rollback-", ".tmp", parent)
                        try {
                            backup.inputStream().use { input ->
                                FileOutputStream(tmp).use { output -> input.copyTo(output) }
                            }
                            java.nio.file.Files.move(
                                tmp.toPath(), target.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING
                            )
                        } finally {
                            if (tmp.exists()) secureDeleteTemp(tmp)
                        }
                    } else {
                        workspaceFailures++
                    }
                }.onFailure { workspaceFailures++ }
            }
            if (journal.workspaceFiles.isNotEmpty()) {
                report.record("工作区文件", workspaceFailures == 0)
            }
            if (journal.remoteWorkspaceFiles.isNotEmpty()) {
                val remoteFailures = rollbackRemoteWorkspaceFiles(journal)
                report.record("远程工作区文件", remoteFailures == 0)
            }
        }
    }.onFailure {
        FileLogger.e(TAG, "日志回滚失败", it)
        report.record("聊天/工作区日志", false)
    }
    return report.summary()
}

/** 配置目录回滚副本总量上限（落盘流式复制）；超限文件只记路径、回滚不删。 */
internal const val MAX_ROLLBACK_CONFIG_BYTES: Long = 256L * 1024 * 1024
internal const val MAX_ROLLBACK_CONFIG_FILES: Int = 20_000

/**
 * 捕获配置目录回滚快照：普通文件流式复制到 [destDir]（不占内存、不受导入侧
 * 配置上限截断），全部既有条目（含符号链接与超限未捕获文件）记入 existingPaths。
 * 此前按导入上限截断捕获、回滚又删掉快照外全部文件，会把未捕获的既有配置删掉。
 */
internal fun captureConfigDir(
    dir: File,
    destDir: File,
    maxBytes: Long = MAX_ROLLBACK_CONFIG_BYTES,
    maxFiles: Int = MAX_ROLLBACK_CONFIG_FILES
): ConfigDirSnapshot {
    if (java.nio.file.Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory) {
        return ConfigDirSnapshot()
    }
    destDir.mkdirs()
    val copies = mutableMapOf<String, File>()
    val existing = mutableSetOf<String>()
    val uncaptured = mutableSetOf<String>()
    var totalBytes = 0L
    var counter = 0
    dir.walkTopDown()
        .onEnter { d -> d == dir || !java.nio.file.Files.isSymbolicLink(d.toPath()) }
        .filter { it != dir && (it.isFile || java.nio.file.Files.isSymbolicLink(it.toPath())) }
        .forEach { file ->
            val rel = file.relativeTo(dir).invariantSeparatorsPath
            existing += rel
            if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath())) return@forEach
            if (copies.size >= maxFiles) {
                uncaptured += rel
                return@forEach
            }
            if (totalBytes + file.length() > maxBytes) {
                uncaptured += rel
                return@forEach
            }
            val copy = File(destDir, "cfg-${counter++}")
            runCatching {
                file.inputStream().use { input ->
                    FileOutputStream(copy).use { output -> input.copyTo(output) }
                }
            }.onSuccess {
                copies[rel] = copy
                totalBytes += file.length()
            }.onFailure {
                secureDeleteTemp(copy)
                uncaptured += rel
            }
        }
    if (uncaptured.isNotEmpty()) {
        FileLogger.w(
            BackupManagerImpl.TAG,
            "回滚快照未捕获 ${uncaptured.size} 个既有文件（超上限/复制失败），" +
                "还原覆盖它们时回滚为部分回滚：${uncaptured.take(5)}"
        )
    }
    return ConfigDirSnapshot(
        copies = copies, existingPaths = existing, uncapturedPaths = uncaptured
    )
}

/**
 * 回滚配置目录到快照状态：只删还原新增的条目（既有路径一律保留，哪怕内容
 * 未捕获），再写回副本内容。写入拒绝符号链接组件，防还原预埋链接把回滚
 * 写到宿主文件。返回失败条目数。
 */
internal fun restoreConfigDir(dir: File, snapshot: ConfigDirSnapshot): Int {
    if (java.nio.file.Files.isSymbolicLink(dir.toPath())) return 1
    var failures = 0
    dir.mkdirs()
    if (dir.isDirectory) {
        dir.walkTopDown()
            .onEnter { d -> d == dir || !java.nio.file.Files.isSymbolicLink(d.toPath()) }
            .filter { it != dir && (it.isFile || java.nio.file.Files.isSymbolicLink(it.toPath())) }
            .forEach { file ->
                val rel = file.relativeTo(dir).invariantSeparatorsPath
                if (rel !in snapshot.existingPaths && !file.delete()) failures++
            }
    }
    snapshot.copies.forEach { (rel, copy) ->
        val target = safeRestoreTarget(dir, rel)
        if (target == null || !copy.isFile) {
            failures++
            return@forEach
        }
        runCatching {
            val parent = target.parentFile ?: error("no parent")
            parent.mkdirs()
            if (SecureFileIo.hasSymlinkComponent(dir.absoluteFile, target)) {
                error("symlink component")
            }
            val tmp = File.createTempFile(".hulicode-rollback-", ".tmp", parent)
            try {
                copy.inputStream().use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                java.nio.file.Files.move(
                    tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            } finally {
                if (tmp.exists()) secureDeleteTemp(tmp)
            }
        }.onFailure { failures++ }
    }
    return failures
}

internal suspend fun BackupManagerImpl.previewImportFromStream(
    input: InputStream,
    password: CharArray?,
    onProgress: (Int) -> Unit = {},
    alreadyDecrypted: Boolean = false
): Result<ImportPreview> {
    require(!alreadyDecrypted || (password == null || password.isEmpty())) {
        "alreadyDecrypted 与口令不能同时提供"
    }
    val pw = password?.takeIf { it.isNotEmpty() }
    return withContext(Dispatchers.IO) {
        onProgress(0)
        FileLogger.i(TAG, "导入预览开始（${if (pw != null) "加密" else "明文"}）")
        runCatching {
            openTar(input, pw).use { source ->
                val wasEncrypted = source.wasEncrypted
                var metadata: BackupMetadata? = null
                var legacySessionCount = 0
                var legacyMessageCount = 0
                val (rawScan, lineCounts) = scanTarEntries(source.tar, countJsonlLines = true) { name, bytes ->
                    metadata = if (name == FILE_LEGACY_SNAPSHOT) {
                        val snapshot = json.decodeFromString(
                            BackupSnapshot.serializer(), String(bytes, Charsets.UTF_8)
                        )
                        checkVersion(snapshot.schemaVersion)
                        checkFormat(snapshot.toMetadata())
                        checkLegacyChatLimits(snapshot)
                        legacySessionCount = snapshot.chatSessions.size
                        legacyMessageCount = snapshot.agentMessages.size
                        snapshot.toMetadata()
                    } else {
                        val meta = json.decodeFromString(
                            BackupMetadata.serializer(), String(bytes, Charsets.UTF_8)
                        )
                        checkVersion(meta.schemaVersion)
                        checkFormat(meta)
                        meta
                    }
                }
                checkLegacyScanShape(rawScan)
                val meta = metadata ?: throw BackupNotBackupException()
                if (!wasEncrypted && !alreadyDecrypted &&
                    (BackupSecurity.plaintextSecretsPresent(meta) ||
                        rawScan.sensitiveWorkspaceFiles > 0)
                ) {
                    throw BackupImportException(
                        context.getString(R.string.backup_plaintext_credentials_rejected)
                    )
                }
                // 旧格式聊天数据在 snapshot 内而非 jsonl，类别推导按实际条数补齐。
                val scan = if (legacySessionCount > 0 || legacyMessageCount > 0) {
                    rawScan.copy(hasSessions = true, hasMessages = legacyMessageCount > 0)
                } else {
                    rawScan
                }
                // 工作区列表以 tar 实际条目为准，不信 metadata.workspaces 自报。
                val metaByName = meta.workspaces.associateBy { it.name }
                val workspaces = scan.workspaceFiles.entries
                    .sortedBy { it.key }
                    .map {
                        WorkspaceBackupMeta(
                            it.key, it.value,
                            metaByName[it.key]?.sourceType ?: "",
                            metaByName[it.key]?.sourcePath ?: ""
                        )
                    }
                ImportPreview(
                    workspaces = workspaces,
                    formatVersion = meta.formatVersion,
                    schemaVersion = meta.schemaVersion,
                    appVersion = meta.appVersion,
                    createdAt = meta.createdAt,
                    providerCount = meta.providers.size,
                    modelCount = meta.modelParameters.size,
                    sessionCount = (lineCounts[FILE_SESSIONS] ?: 0) + legacySessionCount,
                    messageCount = (lineCounts[FILE_MESSAGES] ?: 0) + legacyMessageCount,
                    mcpServerCount = meta.mcpServers.size,
                    remoteConnectionCount = meta.remoteConnections.size,
                    permissionRuleCount = meta.globalPermissionRules.size,
                    skillCount = meta.skills.size,
                    memoryCount = meta.memoryFiles.size,
                    promptFileCount = meta.promptFiles.size,
                    pluginCount = maxOf(meta.plugins.size, scan.pluginIds.size),
                    includesAppSettings = BackupSecurity.hasAppSettings(meta),
                    includesSecrets = meta.includesSecrets,
                    credentialCount = meta.gitCredentials.size + meta.genericCredentials.size,
                    gitCredentialCount = meta.gitCredentials.size,
                    genericCredentialCount = meta.genericCredentials.size,
                    includesCredentials = meta.includesCredentials || meta.gitCredentials.isNotEmpty() || meta.genericCredentials.isNotEmpty(),
                    availableCategories = BackupSecurity.availableCategories(meta, scan),
                    conflictingCategories = conflictingCategories(meta),
                    highRiskCategories = BackupSecurity.highRiskCategories(meta, scan),
                    defaultSelectedCategories = BackupSecurity.defaultSelectedCategories(meta, scan),
                    pluginEntryCount = scan.pluginIds.size,
                    unknownEntryCount = scan.unknownEntries,
                    mcpStdioCount = meta.mcpServers.count { it.isStdio },
                    allowRuleCount = BackupSecurity.allowRuleCount(meta),
                    hasAutoPermissionMode = BackupSecurity.hasAutoPermissionMode(meta),
                    nonRollbackableCategories =
                        BackupSecurity.nonRollbackableCategories(meta, scan),
                    exportWarningCount = meta.exportWarnings.size,
                    groupChatCount = scan.groupChatFiles,
                    appearanceAssetCount = scan.appearanceAssets,
                    backupTargetCount = meta.backupTargets.size,
                    sshKeyCount = meta.sshHostKeys.size + meta.sshLoginKeys.size,
                    imBridgeAccountCount = if (meta.imBridge != null) 1 else 0,
                    sessionAttachmentCount = scan.sessionAttachments,
                    includesBackupSettings = meta.autoBackup != null
                )
            }
        }
        .onSuccess {
            onProgress(100)
            FileLogger.i(TAG, "导入预览完成：${it.providerCount} 供应商 / ${it.modelCount} 模型 / ${it.sessionCount} 会话")
        }
        .onFailure { FileLogger.e(TAG, "导入预览失败", it) }
        .recoverCatching { e -> mapImportError(e, pw) }
    }
}

/**
 * 备份格式自洽校验。只做规模限量，不再按 includes 星号标记与 strippedSecrets 自报标记拒绝：
 * 旧备份缺字段时 strippedSecrets 默认 true、includesCredentials 默认 false，
 * 加密且含凭证的合法备份会被误拒。明文带凭证/密钥的拦截由
 * [BackupSecurity.plaintextSecretsPresent] 按实际内容在导入/预览入口完成，
 * 加密备份则以口令解密成功为据，标记矛盾不构成拒绝理由。
 */
internal fun BackupManagerImpl.checkFormat(meta: BackupMetadata) {
    BackupSecurity.checkMetadataLimits(meta)
}

/** 旧格式聊天三表总量限量（与 jsonl 总行数上限一致）。 */
internal fun checkLegacyChatLimits(snapshot: BackupSnapshot) {
    val total = snapshot.chatSessions.size + snapshot.agentMessages.size + snapshot.todoItems.size
    if (total > BackupSecurity.MAX_JSONL_ROWS) throw BackupCorruptedException()
}

/** 旧格式 snapshot 不得与其它数据条目混杂（预览看一份、还原写另一份的混淆面）。 */
internal fun checkLegacyScanShape(scan: BackupTarScan) {
    if (scan.hasLegacySnapshot &&
        (scan.hasChatHistory || scan.workspaceFiles.isNotEmpty() ||
            scan.pluginIds.isNotEmpty() || scan.unknownEntries > 0 ||
            scan.groupChatFiles > 0 || scan.appearanceAssets > 0 ||
            scan.sshKeyFiles > 0 || scan.sessionAttachments > 0)
    ) {
        throw BackupCorruptedException()
    }
}

/** 备份中实际存在数据的类别（以实际内容 + tar 清单为准，不信 includes* 标记）。 */
internal fun BackupManagerImpl.availableCategories(
    meta: BackupMetadata,
    scan: BackupTarScan = BackupTarScan()
): Set<RestoreCategory> = BackupSecurity.availableCategories(meta, scan)

/** 与当前设备已有同名配置冲突（导入会覆盖本地）的类别。 */
internal suspend fun BackupManagerImpl.conflictingCategories(meta: BackupMetadata): Set<RestoreCategory> {
    val conflicts = mutableSetOf<RestoreCategory>()
    if (meta.providers.isNotEmpty() && aiProviderDao.getAllProvidersOnce().isNotEmpty()) conflicts += RestoreCategory.PROVIDERS
    if (meta.modelParameters.isNotEmpty() && customModelMetadataStore.all().isNotEmpty()) conflicts += RestoreCategory.MODEL_PARAMETERS
    if (meta.mcpServers.isNotEmpty() && mcpConfigRepository.getGlobalServers().isNotEmpty()) conflicts += RestoreCategory.MCP_SERVERS
    if (meta.memoryFiles.isNotEmpty() &&
        com.hulicode.core.security.HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, MEMORY_DIR).listFiles()
            ?.any { it.isFile && it.extension.equals("md", ignoreCase = true) } == true
    ) conflicts += RestoreCategory.MEMORY
    if (meta.plugins.isNotEmpty() && pluginManager.plugins.value.isNotEmpty()) conflicts += RestoreCategory.PLUGINS
    if ((meta.gitCredentials.isNotEmpty() || meta.genericCredentials.isNotEmpty()) &&
        (credentialRepository.getAll().first().isNotEmpty() ||
            genericCredentialRepository.getAll().first().isNotEmpty())
    ) conflicts += RestoreCategory.CREDENTIALS
    return conflicts
}

/** 统计 jsonl 条目数（不解码内容，按换行符计数）。 */
internal fun countJsonlLines(tar: TarArchiveInputStream): Int {
    val buffer = ByteArray(64 * 1024)
    var count = 0
    while (true) {
        val n = tar.read(buffer)
        if (n < 0) break
        for (i in 0 until n) if (buffer[i] == '\n'.code.toByte()) count++
    }
    return count
}

/** 把导入异常映射为带明确中文提示的 [BackupImportException]。 */
internal fun BackupManagerImpl.mapImportError(e: Throwable, pw: CharArray?): Nothing {
    e.rethrowIfFatalOrCancellation()
    when (e) {
        is BackupImportException -> throw e
        is com.hulicode.feature.backup.domain.BackupPasswordRequiredException ->
            throw BackupImportException(
                context.getString(R.string.backup_import_password_required), e
            )
        is BackupWrongPasswordException -> throw BackupImportException(
            context.getString(
                if (e.legacyAmbiguous) R.string.backup_import_wrong_password_legacy
                else R.string.backup_import_wrong_password_retry
            ),
            e
        )
        is BackupCorruptedException -> throw BackupImportException(
            context.getString(R.string.backup_import_file_corrupted_hint),
            e
        )
        is BackupUnsupportedVersionException -> throw BackupImportException(
            context.getString(R.string.backup_import_version_too_new_hint),
            e
        )
        is BackupNotBackupException -> throw BackupImportException(
            context.getString(R.string.backup_import_not_hulicode_backup_hint),
            e
        )
        is BackupDecryptionException -> throw BackupImportException(
            context.getString(R.string.backup_import_file_corrupted_hint),
            e
        )
        is CancellationException -> throw e
        is IllegalStateException -> throw e
        // 能走到这里的 IO/解析失败多为文件截断/传输损坏（如经聊天软件转发被改动），
        // 与「选错文件」区分开；还原写入阶段的失败已在 restoreMeta 按类别抛出。
        is IOException, is SerializationException -> throw BackupImportException(
            context.getString(
                R.string.backup_import_read_failed_detail,
                e.message ?: e::class.simpleName ?: ""
            ),
            e
        )
        else -> throw BackupImportException(
            e.message ?: context.getString(R.string.backup_import_failed),
            e
        )
    }
}

// ── 导入辅助 ──────────────────────────────────────────────

internal suspend fun BackupManagerImpl.restoreFromTar(
    tar: TarArchiveInputStream,
    selected: Set<RestoreCategory>?,
    conflictPolicy: ConflictPolicy,
    selectedWorkspaces: Set<String>?,
    onProgress: (Int) -> Unit = {},
    journal: RestoreJournal? = null,
    /**
     * 第一遍预扫描已解析校验的 metadata（非旧格式时传入）。传入后
     * metadata 在 tar 中的位置不再影响会话/工作区条目的处理；tar 内
     * metadata 条目仍逐字解析并与预扫描结果比对，不一致即拒绝，
     * 防扫描与还原看到两份不同 metadata。
     */
    knownMetadata: BackupMetadata? = null
): RestoreStats {
    val restoreMapping = mutableMapOf<String, Workspace>()
    val importedPlugins = mutableSetOf<String>()
    val pluginDirs = mutableMapOf<String, String?>()
    val pluginBytes = mutableMapOf<String, Long>()
    var metadata: BackupMetadata? = knownMetadata
    var metadataEntrySeen = false
    var legacySnapshot: BackupSnapshot? = null
    var nonLegacyEntries = 0
    val jsonlBudget = com.hulicode.feature.backup.domain.JsonlRowBudget()
    val duplicates = TarDuplicateTracker()
    var stats = RestoreStats()
    var workspaceTotal = knownMetadata?.workspaces
        ?.filter { selectedWorkspaces == null || it.name in selectedWorkspaces }
        ?.sumOf { it.fileCount } ?: 0
    var workspaceDone = 0
    var pluginEntries = 0
    val existingProviderIds = if (conflictPolicy == ConflictPolicy.MERGE) aiProviderDao.getAllProvidersOnce().map { it.id }.toSet() else emptySet()
    val existingConnectionIds = if (conflictPolicy == ConflictPolicy.MERGE) remoteConnectionDao.getAllConnectionsOnce().map { it.id }.toSet() else emptySet()
    val importChatHistory = selected == null || RestoreCategory.CHAT_HISTORY in selected
    val importProviders = selected == null || RestoreCategory.PROVIDERS in selected
    val importRemote = selected == null || RestoreCategory.REMOTE_CONNECTIONS in selected
    val importWorkspaceFiles = selected == null || RestoreCategory.WORKSPACE_FILES in selected
    val importPlugins = selected == null || RestoreCategory.PLUGINS in selected
    val importGroupChat = selected == null || RestoreCategory.GROUP_CHAT in selected
    val importAppearance = selected == null || RestoreCategory.APPEARANCE_ASSETS in selected
    val importSshKeys = selected == null || RestoreCategory.SSH_KEYS in selected
    val importAttachments = selected == null || RestoreCategory.SESSION_ATTACHMENTS in selected
    pendingRestoredBackground = null
    try {
        onProgress(0)
        var entryCount = 0
        var totalBytes = 0L
        var entry = tar.nextEntry
        while (entry != null) {
            entryCount++
            if (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice ||
                entry.isBlockDevice || entry.isFIFO || entry.size < 0
            ) throw BackupCorruptedException()
            // 重复条目第二遍同样拒绝（预扫描已拦，这里防绕过预扫描的
            // 直接调用与扫描/还原之间文件被换）：后写覆盖先写、MERGE
            // 下第二份覆盖第一份刚补入的文件，都不允许。
            duplicates.check(entry.name, entry.isDirectory)
            totalBytes += entry.size
            BackupSecurity.checkTarBudget(entryCount, totalBytes)
            if (entry.name != FILE_LEGACY_SNAPSHOT && !entry.isDirectory) nonLegacyEntries++
            // 旧格式 snapshot 与其它数据条目混杂一律拒绝，且必须在写任何条目前判定。
            if (legacySnapshot != null && entry.name != FILE_LEGACY_SNAPSHOT && !entry.isDirectory) {
                throw BackupCorruptedException()
            }
            when (entry.name) {
                FILE_LEGACY_SNAPSHOT -> {
                    if (entry.size > BackupSecurity.MAX_METADATA_BYTES) throw BackupCorruptedException()
                    if (metadataEntrySeen || legacySnapshot != null ||
                        knownMetadata != null
                    ) throw BackupCorruptedException()
                    val plain = readEntryCapped(tar, BackupSecurity.MAX_METADATA_BYTES)
                    val snapshot = json.decodeFromString(BackupSnapshot.serializer(), String(plain, Charsets.UTF_8))
                    checkVersion(snapshot.schemaVersion)
                    checkFormat(snapshot.toMetadata())
                    checkLegacyChatLimits(snapshot)
                    if (nonLegacyEntries > 0) throw BackupCorruptedException()
                    // 旧格式不边读边写：先扫完整包（总量/重复/混杂条目都验完）再还原，
                    // 否则 snapshot 之后跟一个超限/损坏条目时数据已写一半只能靠回滚。
                    legacySnapshot = snapshot
                }
                FILE_METADATA -> {
                    if (entry.size > BackupSecurity.MAX_METADATA_BYTES) throw BackupCorruptedException()
                    if (metadataEntrySeen || legacySnapshot != null) throw BackupCorruptedException()
                    metadataEntrySeen = true
                    val plain = readEntryCapped(tar, BackupSecurity.MAX_METADATA_BYTES)
                    val meta = json.decodeFromString(BackupMetadata.serializer(), String(plain, Charsets.UTF_8))
                    checkVersion(meta.schemaVersion)
                    checkFormat(meta)
                    // 预扫描与还原必须看到同一份 metadata：不一致说明
                    // 两遍之间文件被换或包内混淆，直接拒绝不写元数据段。
                    if (knownMetadata != null && meta != knownMetadata) {
                        throw BackupCorruptedException()
                    }
                    metadata = meta
                    workspaceTotal = meta.workspaces
                        .filter { selectedWorkspaces == null || it.name in selectedWorkspaces }
                        .sumOf { it.fileCount }
                    onProgress(10)
                }
                FILE_SESSIONS -> {
                    if (!importChatHistory) {
                        tar.skipEntryBytes()
                        entry = tar.nextEntry
                        continue
                    }
                    var inserted = 0
                    restoreJsonl(tar, ChatSessionDto.serializer(), jsonlBudget) { dtos ->
                        var entities = dtos.map { dto ->
                            restoreSessionWorkspace(dto, restoreMapping, metadata).toEntity()
                        }
                        if (conflictPolicy == ConflictPolicy.MERGE) {
                            // MERGE 只补充缺失：已有会话不被备份覆盖。
                            val existing = chatSessionDao.getByIds(
                                entities.map { it.id }.distinct()
                            ).map { it.id }.toSet()
                            entities = entities.filter { it.id !in existing }
                        }
                        recordPriorSessions(journal, entities.map { it.id })
                        if (entities.isNotEmpty()) chatSessionDao.upsertAll(entities)
                        inserted += entities.size
                    }
                    FileLogger.i(TAG, "恢复会话 $inserted 条")
                    stats += RestoreStats(chatSessions = inserted)
                    onProgress(15)
                }
                FILE_MESSAGES -> {
                    if (!importChatHistory) {
                        tar.skipEntryBytes()
                        entry = tar.nextEntry
                        continue
                    }
                    var inserted = 0
                    restoreJsonl(tar, AgentMessageDto.serializer(), jsonlBudget) { dtos ->
                        var entities = dtos.map { dto ->
                            // 附件 localPath 是旧设备绝对路径，全量还原一律清空，
                            // 靠 containerPath 在目标工作区定位附件本体。
                            dto.copy(
                                attachmentsJson = dto.attachmentsJson?.let {
                                    clearAttachmentLocalPaths(it)
                                }
                            ).toEntity()
                        }
                        if (conflictPolicy == ConflictPolicy.MERGE) {
                            val existing = agentMessageDao.getByIds(
                                entities.map { it.id }.distinct()
                            ).map { it.id }.toSet()
                            entities = entities.filter { it.id !in existing }
                        }
                        recordPriorMessages(journal, entities.map { it.id })
                        if (entities.isNotEmpty()) agentMessageDao.insertAll(entities)
                        inserted += entities.size
                    }
                    FileLogger.i(TAG, "恢复消息 $inserted 条")
                    stats += RestoreStats(agentMessages = inserted)
                    onProgress(35)
                }
                FILE_TODOS -> {
                    if (!importChatHistory) {
                        tar.skipEntryBytes()
                        entry = tar.nextEntry
                        continue
                    }
                    var inserted = 0
                    restoreJsonl(tar, TodoItemDto.serializer(), jsonlBudget) { dtos ->
                        var entities = dtos.map { it.toEntity() }
                        if (conflictPolicy == ConflictPolicy.MERGE) {
                            val existing = todoItemDao.getByIds(
                                entities.map { it.id }.distinct()
                            ).map { it.id }.toSet()
                            entities = entities.filter { it.id !in existing }
                        }
                        recordPriorTodos(journal, entities.map { it.id })
                        if (entities.isNotEmpty()) todoItemDao.upsertAll(entities)
                        inserted += entities.size
                    }
                    FileLogger.i(TAG, "恢复待办 $inserted 条")
                    stats += RestoreStats(todoItems = inserted)
                    onProgress(45)
                }
                else -> {
                    when {
                        entry.name.startsWith(WORKSPACE_PREFIX) -> {
                            if (!importWorkspaceFiles) {
                        tar.skipEntryBytes()
                        entry = tar.nextEntry
                        continue
                    }
                            val delta = restoreWorkspaceEntry(
                                tar, entry.name, selectedWorkspaces, restoreMapping, journal,
                                conflictPolicy, entry.isDirectory, entry.mode, metadata
                            )
                            stats += delta
                            if (delta.workspaceFiles > 0) {
                                workspaceDone++
                                if (workspaceTotal > 0) {
                                    onProgress(45 + (workspaceDone * 35 / workspaceTotal))
                                }
                            }
                        }
                        entry.name.startsWith(PLUGIN_PREFIX) -> {
                            if (!importPlugins) {
                                tar.skipEntryBytes()
                                entry = tar.nextEntry
                                continue
                            }
                            if (restorePluginEntry(
                                    tar, entry, importedPlugins, pluginDirs, pluginBytes,
                                    conflictPolicy
                                ) == TarEntryRestoreOutcome.FAILED
                            ) {
                                stats += RestoreStats(failures = 1)
                            }
                            pluginEntries++
                            onProgress((80 + pluginEntries.coerceAtMost(10)).coerceAtMost(90))
                        }
                        entry.name.startsWith(GROUPCHAT_PREFIX) ||
                            entry.name.startsWith(APPEARANCE_PREFIX) ||
                            entry.name.startsWith(SSHKEYS_PREFIX) -> {
                            val wanted = when {
                                entry.name.startsWith(GROUPCHAT_PREFIX) -> importGroupChat
                                entry.name.startsWith(APPEARANCE_PREFIX) -> importAppearance
                                else -> importSshKeys
                            }
                            if (!wanted || entry.isDirectory) {
                                tar.skipEntryBytes()
                                entry = tar.nextEntry
                                continue
                            }
                            // 新增段单文件封顶 64MiB（背景图/字体/群聊消息足够），
                            // 超限按损坏包拒绝，不整读撑爆内存。
                            val content = readEntryCapped(tar, 64L * 1024 * 1024)
                            val outcome = restoreExtraFileEntry(
                                entry.name, content, conflictPolicy
                            )
                            stats += when {
                                outcome == TarEntryRestoreOutcome.FAILED ->
                                    RestoreStats(failures = 1)
                                outcome == TarEntryRestoreOutcome.SKIPPED ->
                                    RestoreStats()
                                entry.name.startsWith(GROUPCHAT_PREFIX) ->
                                    RestoreStats(groupChatFiles = 1)
                                entry.name.startsWith(APPEARANCE_PREFIX) ->
                                    RestoreStats(appearanceAssets = 1)
                                else -> RestoreStats(sshKeys = 1)
                            }
                        }
                        entry.name.startsWith(ATTACHMENTS_PREFIX) -> {
                            if (!importAttachments || entry.isDirectory) {
                                tar.skipEntryBytes()
                                entry = tar.nextEntry
                                continue
                            }
                            val segments = entry.name.split("/", limit = 3)
                            if (segments.size != 3 || segments[2].contains('/')) {
                                stats += RestoreStats(failures = 1)
                            } else {
                                val delta = restoreWorkspaceEntry(
                                    tar,
                                    WORKSPACE_PREFIX + segments[1] +
                                        "/.hulicode/attachments/" + segments[2],
                                    selectedWorkspaces, restoreMapping, journal,
                                    conflictPolicy, false, entry.mode, metadata
                                )
                                stats += RestoreStats(
                                    sessionAttachments = delta.workspaceFiles,
                                    failures = delta.failures
                                )
                            }
                        }
                    }
                }
            }
            entry = tar.nextEntry
        }
        legacySnapshot?.let { snapshot ->
            if (nonLegacyEntries > 0) throw BackupCorruptedException()
            val legacy = restoreLegacy(snapshot, selected, conflictPolicy, journal)
            onProgress(100)
            return legacy
        }
        // 预扫描见过 metadata、第二遍却没有：两遍之间文件被换，拒绝。
        if (knownMetadata != null && !metadataEntrySeen) throw BackupCorruptedException()
        val meta = metadata ?: run {
            FileLogger.e(TAG, "导入失败：tar 中缺少 metadata.json")
            throw BackupNotBackupException()
        }
        onProgress(90)
        FileLogger.i(TAG, "tar 解析完成，开始还原元数据段")
        val finalStats = stats + restoreMeta(meta, selected, conflictPolicy, existingProviderIds, existingConnectionIds)
        // 插件区段未勾选时 importedPlugins 为空，不触发插件 import.finished（不执行插件代码）。
        if (importedPlugins.isNotEmpty()) {
            pluginArchive.finishImport(importedPlugins, finalStats.toJson())
        }
        onProgress(100)
        return finalStats
    } finally {
        pluginArchive.cleanupImport(importedPlugins)
    }
}

/**
 * 逐行解析 jsonl 条目，每 [PAGE_SIZE] 条回调一次批量插入；返回该文件的总条数。
 * [budget] 在三表间共享：上限是总量，逐文件计数会让三表各塞满上限绕过限制。
 */
internal suspend fun <T> BackupManagerImpl.restoreJsonl(
    tar: TarArchiveInputStream,
    serializer: KSerializer<T>,
    budget: com.hulicode.feature.backup.domain.JsonlRowBudget =
        com.hulicode.feature.backup.domain.JsonlRowBudget(),
    insert: suspend (List<T>) -> Unit
): Int {
    val buffer = ByteArray(64 * 1024)
    val line = ByteArrayOutputStream(16 * 1024)
    val batch = ArrayList<T>(PAGE_SIZE)
    var count = 0
    while (true) {
        val n = tar.read(buffer)
        if (n < 0) break
        var start = 0
        for (i in 0 until n) {
            if (buffer[i] == '\n'.code.toByte()) {
                line.write(buffer, start, i - start)
                start = i + 1
                if (line.size() > BackupSecurity.MAX_JSONL_LINE_BYTES) throw BackupCorruptedException()
                if (line.size() > 0) {
                    budget.addRow()
                    // 注意：ByteArrayOutputStream.toString(Charset) 是 API 33 才有的方法，
                    // 在 Android 13 以下会抛 NoSuchMethodError，必须用 String(byte[], Charset) 构造器。
                    batch.add(json.decodeFromString(serializer, String(line.toByteArray(), Charsets.UTF_8)))
                    line.reset()
                    if (batch.size >= PAGE_SIZE) {
                        count += batch.size
                        insert(batch.toList())
                        batch.clear()
                    }
                } else {
                    line.reset()
                }
            }
        }
        line.write(buffer, start, n - start)
        if (line.size() > BackupSecurity.MAX_JSONL_LINE_BYTES) throw BackupCorruptedException()
    }
    if (line.size() > 0) {
        budget.addRow()
        batch.add(json.decodeFromString(serializer, String(line.toByteArray(), Charsets.UTF_8)))
    }
    if (batch.isNotEmpty()) {
        count += batch.size
        insert(batch.toList())
    }
    return count
}

internal fun BackupManagerImpl.checkVersion(schemaVersion: Int) {
    if (schemaVersion > currentSchemaVersion()) {
        throw BackupUnsupportedVersionException(schemaVersion, reason = "schema")
    }
}

/** 旧格式（单文件 snapshot.json 完整快照）还原。 */
internal suspend fun BackupManagerImpl.restoreLegacy(
    snapshot: BackupSnapshot,
    selected: Set<RestoreCategory>? = null,
    conflictPolicy: ConflictPolicy = ConflictPolicy.OVERWRITE,
    journal: RestoreJournal? = null
): RestoreStats {
    var stats = restoreMeta(snapshot.toMetadata(), selected, conflictPolicy)
    val importChatHistory = selected == null || RestoreCategory.CHAT_HISTORY in selected
    if (!importChatHistory) return stats
    var sessionCount = 0
    var messageCount = 0
    var todoCount = 0
    if (snapshot.chatSessions.isNotEmpty()) {
        // 按备份中的工作区路径逐个解析到目标工作区（不存在则自动创建空工作区），不再全部塞进当前工作区。
        val restoreMapping = mutableMapOf<String, Workspace>()
        var entities = snapshot.chatSessions.map {
            restoreSessionWorkspace(it, restoreMapping).toEntity()
        }
        if (conflictPolicy == ConflictPolicy.MERGE) {
            val existing = entities.map { it.id }.distinct().chunked(500)
                .flatMap { chatSessionDao.getByIds(it) }.map { it.id }.toSet()
            entities = entities.filter { it.id !in existing }
        }
        recordPriorSessions(journal, entities.map { it.id })
        if (entities.isNotEmpty()) chatSessionDao.upsertAll(entities)
        sessionCount = entities.size
    }
    if (snapshot.agentMessages.isNotEmpty()) {
        var entities = snapshot.agentMessages.map { it.toEntity() }
        if (conflictPolicy == ConflictPolicy.MERGE) {
            val existing = entities.map { it.id }.distinct().chunked(500)
                .flatMap { agentMessageDao.getByIds(it) }.map { it.id }.toSet()
            entities = entities.filter { it.id !in existing }
        }
        recordPriorMessages(journal, entities.map { it.id })
        if (entities.isNotEmpty()) agentMessageDao.insertAll(entities)
        messageCount = entities.size
    }
    if (snapshot.todoItems.isNotEmpty()) {
        var entities = snapshot.todoItems.map { it.toEntity() }
        if (conflictPolicy == ConflictPolicy.MERGE) {
            val existing = entities.map { it.id }.distinct().chunked(500)
                .flatMap { todoItemDao.getByIds(it) }.map { it.id }.toSet()
            entities = entities.filter { it.id !in existing }
        }
        recordPriorTodos(journal, entities.map { it.id })
        if (entities.isNotEmpty()) todoItemDao.upsertAll(entities)
        todoCount = entities.size
    }
    return stats + RestoreStats(
        chatSessions = sessionCount,
        agentMessages = messageCount,
        todoItems = todoCount
    )
}

/** 跳过当前 tar 条目的剩余字节，使下一条 nextEntry 能正确定位。 */
private fun TarArchiveInputStream.skipEntryBytes() {
    val buffer = ByteArray(64 * 1024)
    while (read(buffer) >= 0) Unit
}

/** 元数据段还原（小表 + 应用设置），新旧格式共用。 */
internal suspend fun BackupManagerImpl.restoreMeta(
    meta: BackupMetadata,
    selected: Set<RestoreCategory>? = null,
    conflictPolicy: ConflictPolicy = ConflictPolicy.OVERWRITE,
    existingProviderIds: Set<String> = emptySet(),
    existingConnectionIds: Set<String> = emptySet()
): RestoreStats {
    FileLogger.i(
        TAG,
        "还原元数据：providers=${meta.providers.size} remoteConnections=${meta.remoteConnections.size} remoteMounts=${meta.remoteMounts.size} " +
            "mcpServers=${meta.mcpServers.size} permissionRules=${meta.globalPermissionRules.size} syncSettings=${meta.syncSettings != null}"
    )
    // 还原阶段标记：任一类别写入失败时报具体类别与原因，不再笼统报「不是有效备份」
    // （预览已通过说明文件本身有效，92% 处失败是还原写入问题）。
    var restoreStage = context.getString(R.string.backup_restore_stage_providers)
    var restoredMemoryFiles = 0
    var restoredSkills = 0
    var restoredPrompts = 0
    var restoreFailures = 0
    var restoredGitCredentials = 0
    var restoredGenericCredentials = 0
    // 统计按实际写入计，不按 metadata 自报条数（MERGE 跳过、非法条目
    // 丢弃、未安装插件等都不算恢复成功）。
    var restoredProviders = 0
    var restoredRemoteConnections = 0
    var restoredRemoteMounts = 0
    var restoredMcpServers = 0
    var restoredPermissionRules = 0
    var restoredModelParameters = 0
    var restoredPlugins = 0
    var restoredAppSettings = 0
    var extraCounts = ExtraRestoreCounts()
    // 新设备/未装容器时配置目录可能不存在，技能/记忆/MCP/权限等文件写入会 IO 失败；
    // 还原前先建好目录，避免整包在元数据段失败回滚。
    runCatching { containerInstaller.hulicodeDir.mkdirs() }
    try {
    val importProviders = selected == null || RestoreCategory.PROVIDERS in selected
    if (importProviders && meta.providers.isNotEmpty()) {
        val providers = if (conflictPolicy == ConflictPolicy.MERGE) {
            // 以还原当下本地实际 id 为准（旧格式路径未预传 existing 集合）。
            val existing = existingProviderIds +
                aiProviderDao.getAllProvidersOnce().map { it.id }
            // 同 id 重复条目只认第一条，防第二条覆盖第一条刚写入的
            // 供应商（含其 Key）或绕过 MERGE 既有检查。
            meta.providers.distinctBy { it.id }.filter { it.id !in existing }
        } else {
            meta.providers.distinctBy { it.id }
        }
        val entities = providers.map { it.toEntity(aiProviderDao.getProviderById(it.id)) }
        if (entities.isNotEmpty()) aiProviderDao.insertAllProviders(entities)
        // 恢复直写 DAO 不经 saveProvider：并发上限立即同步回限流器，
        // 否则权威上限仍是恢复前的值与恢复后配置脱节。
        syncConcurrencyLimitsFromDb()
        restoredProviders = entities.map { it.id }.distinct().size
    }
    restoreStage = context.getString(R.string.backup_restore_stage_remote)
    val importRemote = selected == null || RestoreCategory.REMOTE_CONNECTIONS in selected
    if (importRemote && meta.remoteConnections.isNotEmpty()) {
        val connections = if (conflictPolicy == ConflictPolicy.MERGE) {
            val existing = existingConnectionIds +
                remoteConnectionDao.getAllConnectionsOnce().map { it.id }
            meta.remoteConnections.distinctBy { it.id }
                .filter { it.id !in existing }
        } else {
            meta.remoteConnections.distinctBy { it.id }
        }
        val entities = connections.mapNotNull {
            it.toEntity(remoteConnectionDao.getConnectionById(it.id))
        }
        if (entities.isNotEmpty()) remoteConnectionDao.insertAllConnections(entities)
        restoredRemoteConnections = entities.map { it.id }.distinct().size
        restoreFailures += connections.size - entities.size
    }
    if (importRemote && meta.remoteMounts.isNotEmpty()) {
        // 指向已移除协议（旧版本的本地通道）的挂载一并跳过，避免外键约束失败。
        // MERGE 时已有挂载不被覆盖（此前挂载无条件 upsert）。
        val connectionIds = remoteConnectionDao.getAllConnectionsOnce().map { it.id }.toSet()
        val existingMountIds = if (conflictPolicy == ConflictPolicy.MERGE) {
            remoteConnectionDao.getAllMountsOnce().map { it.id }.toSet()
        } else {
            emptySet()
        }
        val mounts = meta.remoteMounts.distinctBy { it.id }.map { it.toEntity() }
            .filter { it.connectionId in connectionIds && it.id !in existingMountIds }
        if (mounts.isNotEmpty()) remoteConnectionDao.insertAllMounts(mounts)
        restoredRemoteMounts = mounts.map { it.id }.distinct().size
    }
    restoreStage = context.getString(R.string.backup_restore_stage_mcp)
    val importMcp = selected == null || RestoreCategory.MCP_SERVERS in selected
    if (importMcp && meta.mcpServers.isNotEmpty()) {
        // 还原的 MCP 一律禁用：stdio command 不得因还原备份被 reload 自动执行，用户手动启用。
        // MERGE 时只追加本地没有的 server，本地已有配置不被冲掉。
        val existingServers = mcpConfigRepository.getGlobalServers()
        val servers = if (conflictPolicy == ConflictPolicy.MERGE) {
            BackupSecurity.mergeRestoredMcpServers(existingServers, meta.mcpServers)
        } else {
            BackupSecurity.disableRestoredMcpServers(meta.mcpServers)
        }
        check(mcpConfigRepository.setGlobalServers(servers)) {
            "MCP 配置无法解析，还原写入被拒绝"
        }
        mcpManager.reload()
        restoredMcpServers = if (conflictPolicy == ConflictPolicy.MERGE) {
            (servers.size - existingServers.size).coerceAtLeast(0)
        } else {
            servers.map { it.name }.distinct().size
        }
    }
    restoreStage = context.getString(R.string.backup_restore_stage_rules)
    val importRules = selected == null || RestoreCategory.PERMISSION_RULES in selected
    if (importRules && meta.globalPermissionRules.isNotEmpty()) {
        // MERGE 时本地规则保留、只追加不重复的，本地决定不被备份 ALLOW 覆盖。
        val existingRules = permissionRulesRepository.getGlobalRulesOnce()
        val rules = if (conflictPolicy == ConflictPolicy.MERGE) {
            BackupSecurity.mergeRestoredPermissionRules(
                existingRules, meta.globalPermissionRules
            )
        } else {
            meta.globalPermissionRules
        }
        permissionRulesRepository.setGlobalRules(rules)
        restoredPermissionRules = if (conflictPolicy == ConflictPolicy.MERGE) {
            (rules.size - existingRules.size).coerceAtLeast(0)
        } else {
            rules.distinctBy { it.toolName to it.pattern }.size
        }
    }
    // 应用设置以实际内容为准（不信 includesAppSettings 自报）：标记为假但塞了
    // 代理/AUTO 等字段时类别已在预览暴露、用户勾选后才到这里；标记为假且全是
    // 默认值（未勾选应用设置的导出）不得拿默认值覆盖本地设置。
    restoreStage = context.getString(R.string.backup_restore_stage_app_settings)
    // MERGE 语义是只补充缺失、不覆盖已有；应用设置是单例且无法区分
    // 「本地未设置」与「本地就是默认值」，MERGE 时整段跳过保留本地，
    // 需要应用备份设置时选覆盖策略（此前 MERGE 仍全量覆盖）。
    if ((selected == null || RestoreCategory.APP_SETTINGS in selected) &&
        conflictPolicy != ConflictPolicy.MERGE &&
        BackupSecurity.hasAppSettings(meta)
    ) {
        restoredAppSettings = 1
        // 全量设置备份（includesAppSettings=true）才按备份值全覆盖（含默认值）；
        // 只是部分字段非默认触发类别时，只应用实际携带的非默认字段，
        // 其余字段的默认值不得把本地设置冲回默认。
        val full = meta.includesAppSettings
        meta.themeMode?.let { themeSettingsRepository.restore(it) }
        if (full || meta.themePresetId != null || meta.dynamicColorEnabled) {
            themeSettingsRepository.restoreColors(meta.themePresetId, meta.dynamicColorEnabled)
        }
        if (full || meta.fontMode != null || meta.fontScale != 1f ||
            meta.fontLineHeightScale != 1f
        ) {
            val restoredFontFile = listOf("ttf", "otf", "ttc")
                .map { File(File(context.filesDir, "fonts"), "custom.$it") }
                .firstOrNull { it.isFile }
            fontSettingsRepository.restore(
                com.hulicode.feature.settings.domain.model.FontSettings(
                    mode = runCatching {
                        com.hulicode.feature.settings.domain.model.FontMode.valueOf(meta.fontMode ?: "")
                    }.getOrDefault(com.hulicode.feature.settings.domain.model.FontMode.SYSTEM),
                    customFontPath = restoredFontFile?.absolutePath,
                    customFontName = meta.customFontName,
                    fontScale = meta.fontScale,
                    lineHeightScale = meta.fontLineHeightScale
                )
            )
        }
        if (full || meta.keepaliveEnabled) keepaliveSettingsRepository.restore(meta.keepaliveEnabled)
        if (full || meta.liveNotificationEnabled) {
            liveNotificationSettingsRepository.restore(meta.liveNotificationEnabled)
        }
        if (full || meta.approvalNotificationEnabled) {
            approvalNotificationSettingsRepository.restore(meta.approvalNotificationEnabled)
        }
        if (full || meta.screenOnEnabled) screenOnSettingsRepository.restore(meta.screenOnEnabled)
        // 禁止截屏录屏恢复口径：旧备份无此字段（null）不重开也不关闭现有
        // 开关；备份显式为 true 时恢复保护；显式为 false（关保护）不静默
        // 生效，保留现有开关，用户需在设置里手动关闭。
        if (meta.screenCaptureBlocked == true) {
            screenCaptureSettingsRepository.restore(true)
        }
        if (full || meta.agentSoundEnabled) agentSoundSettingsRepository.restore(meta.agentSoundEnabled)
        if (full || !meta.autoRemoveStaleModels) {
            generalSettingsRepository.restoreAutoRemoveStaleModels(meta.autoRemoveStaleModels)
        }
        if (full || meta.startupSessionMode != null) {
            generalSettingsRepository.restoreStartupSessionMode(meta.startupSessionMode)
        }
        if (full || meta.defaultSessionMode != null) {
            generalSettingsRepository.restoreDefaultSessionMode(meta.defaultSessionMode)
        }
        if (full || meta.firstByteTimeoutSec != 300) {
            generalSettingsRepository.restoreFirstByteTimeoutSec(meta.firstByteTimeoutSec)
        }
        if (full || meta.streamIdleTimeoutSec != 300) {
            generalSettingsRepository.restoreStreamIdleTimeoutSec(meta.streamIdleTimeoutSec)
        }
        if (full || meta.maxNetworkRetries != 6) {
            generalSettingsRepository.restoreMaxNetworkRetries(meta.maxNetworkRetries)
        }
        if (full || meta.retryBaseDelaySec != 1) {
            generalSettingsRepository.restoreRetryBaseDelaySec(meta.retryBaseDelaySec)
        }
        if (full || meta.retryMaxDelaySec != 10) {
            generalSettingsRepository.restoreRetryMaxDelaySec(meta.retryMaxDelaySec)
        }
        if (full || meta.enterToSend) generalSettingsRepository.restoreEnterToSend(meta.enterToSend)
        if (full || meta.compactionThresholdPercent != 90) {
            generalSettingsRepository.restoreCompactionThresholdPercent(meta.compactionThresholdPercent)
        }
        if (full || meta.sendFileMaxSizeMb != 100) {
            generalSettingsRepository.restoreSendFileMaxSizeMb(meta.sendFileMaxSizeMb)
        }
        if (full || meta.deleteExternalWorkspaceSessions) {
            generalSettingsRepository.restoreDeleteExternalWorkspaceSessions(
                meta.deleteExternalWorkspaceSessions
            )
        }
        if (full || meta.logLevel != null) logSettingsRepository.restore(meta.logLevel)
        if (meta.visionProviderId.isNotBlank() || meta.visionModel.isNotBlank()) {
            visionModelSettingsRepository.setVisionModel(meta.visionProviderId, meta.visionModel)
        }
        if (meta.compactionProviderId.isNotBlank() || meta.compactionModel.isNotBlank()) {
            compactionModelSettingsRepository.setCompactionModel(meta.compactionProviderId, meta.compactionModel)
        }
        meta.syncSettings?.let { syncSettingsRepository.restore(it) }
        // 以下字段此前只导出不还原（换机后丢失）：默认/标题/图像模型、语言、
        // 安全拦截、背景透明度、推送、更新、远程参数、执行模式、容器与代理。
        if (meta.defaultProviderId.isNotBlank() || meta.defaultModel.isNotBlank()) {
            defaultModelSettingsRepository.setDefaultModel(meta.defaultProviderId, meta.defaultModel)
        }
        if (meta.titleProviderId.isNotBlank() || meta.titleModel.isNotBlank()) {
            titleModelSettingsRepository.setTitleModel(meta.titleProviderId, meta.titleModel)
        }
        if (meta.imageGenProviderId.isNotBlank() || meta.imageGenModel.isNotBlank()) {
            imageGenModelSettingsRepository.setImageGenModel(meta.imageGenProviderId, meta.imageGenModel)
        }
        if (meta.languageTag != null || meta.includesAppSettings) {
            languageSettingsRepository.restore(meta.languageTag)
        }
        if (full || meta.disableSafetyInterception) {
            toolSafetySettingsRepository.setDisableSafetyInterception(meta.disableSafetyInterception)
        }
        meta.backgroundAlpha?.let { backgroundSettingsRepository.setBackgroundAlpha(it) }
        meta.pushNotification?.let { dto ->
            val existing = pushNotificationSettingsRepository.snapshot()
            pushNotificationSettingsRepository.setEnabled(dto.enabled)
            pushNotificationSettingsRepository.setNotifyOnComplete(dto.notifyOnComplete)
            pushNotificationSettingsRepository.setNotifyOnFailure(dto.notifyOnFailure)
            pushNotificationSettingsRepository.setNotifyOnApproval(dto.notifyOnApproval)
            pushNotificationSettingsRepository.setWebhookEnabled(dto.webhookEnabled)
            val webhookType = runCatching {
                com.hulicode.feature.settings.data.repository.PushWebhookType.valueOf(dto.webhookType)
            }.getOrDefault(existing.webhookType)
            pushNotificationSettingsRepository.setWebhookType(webhookType)
            // 未含密钥导出时 webhookUrl 被剥离为空：同类型时保留本地已有地址，不抹掉。
            val webhookUrl = when {
                dto.webhookUrl.isNotBlank() -> dto.webhookUrl
                !meta.pushNotificationSecrets && webhookType == existing.webhookType ->
                    existing.webhookUrl
                else -> ""
            }
            pushNotificationSettingsRepository.setWebhookUrl(webhookUrl)
            pushNotificationSettingsRepository.setEmailEnabled(dto.emailEnabled)
            pushNotificationSettingsRepository.setSmtpHost(dto.smtpHost)
            pushNotificationSettingsRepository.setSmtpPort(dto.smtpPort.coerceIn(1, 65535))
            pushNotificationSettingsRepository.setSmtpUsername(dto.smtpUsername)
            // smtpPassword 为 null 表示导出时剥离：同主机+用户名时保留本地密码。
            val smtpPassword = dto.smtpPassword ?: if (
                dto.smtpHost == existing.smtpHost && dto.smtpUsername == existing.smtpUsername
            ) {
                existing.smtpPassword
            } else {
                ""
            }
            pushNotificationSettingsRepository.setSmtpPassword(smtpPassword)
            pushNotificationSettingsRepository.setSmtpFrom(dto.smtpFrom)
            pushNotificationSettingsRepository.setSmtpTo(dto.smtpTo)
            pushNotificationSettingsRepository.setSmtpSecurity(
                runCatching {
                    com.hulicode.feature.settings.data.repository.PushEmailSecurity
                        .valueOf(dto.smtpSecurity)
                }.getOrDefault(existing.smtpSecurity)
            )
        }
        if (full || !meta.updateAutoCheckEnabled) {
            updateCheckSettingsRepository.autoCheckEnabled = meta.updateAutoCheckEnabled
        }
        if (full || meta.updateChannel != "STABLE") {
            runCatching {
                com.hulicode.feature.settings.data.repository.UpdateChannel.valueOf(meta.updateChannel)
            }.getOrNull()?.let { updateCheckSettingsRepository.channel = it }
        }
        if (full || meta.sftpChannelLimit != 3) {
            generalSettingsRepository.setSftpChannelLimit(meta.sftpChannelLimit)
        }
        if (full || !meta.sandboxKeepaliveEnabled) {
            generalSettingsRepository.setSandboxKeepaliveEnabled(meta.sandboxKeepaliveEnabled)
        }
        if (full || !meta.remoteSystemStatsEnabled) {
            generalSettingsRepository.setRemoteSystemStatsEnabled(meta.remoteSystemStatsEnabled)
        }
        meta.containerConfig?.let { config ->
            val existingProfiles = containerSettings.customProfilesFlow.first()
                .associateBy { it.id }
            // 还原的 profile 不可信：extraBindings/extraArgs 可把 credentials-private
            // 绑进容器、id 可穿越 rootfs 目录，必须净化后才落盘（非法整条丢弃）。
            val sanitizedProfiles = config.customProfiles.mapNotNull { profile ->
                com.hulicode.feature.execution.domain.ContainerProfileSafety
                    .sanitizeRestoredProfile(profile)
                    .also {
                        if (it == null) {
                            FileLogger.w(TAG, "还原容器 profile 已丢弃（不安全）: id=${profile.id}")
                        }
                    }
            }
            sanitizedProfiles.forEach { profile ->
                // 未含密钥导出时 env 值被剥离为空：仅当除 env 外与本地
                // 同 id profile 完全一致时才继承本地 env 秘密。同 id 不是
                // 身份证明，改过 bindings/args/rootfs 的 profile 不得借
                // 继承把本地令牌注入它控制的容器。
                val existing = existingProfiles[profile.id]
                val restored = if (existing != null &&
                    profile.env.values.all { it.isBlank() } &&
                    existing.env.values.any { it.isNotBlank() } &&
                    BackupSecurity.canInheritProfileEnv(existing, profile)
                ) {
                    profile.copy(
                        env = profile.env.mapValues { (key, value) ->
                            value.ifBlank { existing.env[key].orEmpty() }
                        }
                    )
                } else {
                    profile
                }
                runCatching { containerSettings.upsertCustomProfile(restored) }.onFailure { restoreFailures++; FileLogger.w(TAG, "恢复容器档案失败: ${it.message}") }
                    .onFailure { FileLogger.w(TAG, "恢复容器 profile 失败: ${it.message}") }
            }
            val knownIds = existingProfiles.keys + sanitizedProfiles.map { it.id } +
                com.hulicode.feature.execution.domain.ContainerProfile.BUILTIN_ID
            if (config.defaultContainerId in knownIds) {
                runCatching { containerSettings.setDefaultContainerId(config.defaultContainerId) }.onFailure { restoreFailures++ }
            }
            if (config.activeProfileId in knownIds) {
                runCatching { containerSettings.setActiveProfile(config.activeProfileId) }.onFailure { restoreFailures++ }
            }
        }
        meta.proxyConfig?.let { dto ->
            val existing = proxySettingsRepository.config.value
            val type = runCatching {
                com.hulicode.core.net.ProxyType.valueOf(dto.type)
            }.getOrDefault(existing.type)
            proxySettingsRepository.setType(type)
            proxySettingsRepository.setHost(dto.host)
            proxySettingsRepository.setPort(dto.port.coerceIn(0, 65535))
            proxySettingsRepository.setUsername(dto.username)
            // password 为 null 表示导出时剥离：同类型+主机+端口+用户名时保留本地密码。
            val password = dto.password ?: if (
                type == existing.type && dto.host == existing.host &&
                dto.port == existing.port && dto.username == existing.username
            ) {
                existing.password
            } else {
                ""
            }
            proxySettingsRepository.setPassword(password)
            proxySettingsRepository.setNoProxy(dto.noProxy)
            proxySettingsRepository.setEnabled(dto.enabled)
        }
        meta.executionMode?.let { mode ->
            runCatching {
                com.hulicode.feature.execution.domain.ExecutionMode.valueOf(mode)
            }.getOrNull()?.let { executionModeStore.setExecutionMode(it) }
        }
        // 激活后端只接受本机已注册的后端 id，任意字符串不得落盘
        // （未知 id 会让后续命令执行目标不可预测）。
        meta.activeBackendId?.takeIf { it.isNotBlank() }?.let { backendId ->
            if (executionBackendRegistry.backends.value.any { it.id == backendId }) {
                executionModeStore.setActiveBackendId(backendId)
            } else {
                restoreFailures++
                FileLogger.w(TAG, "还原的 activeBackendId 未注册，已忽略：$backendId")
            }
        }
    }
    restoreStage = context.getString(R.string.backup_restore_stage_model_parameters)
    if (selected == null || RestoreCategory.MODEL_PARAMETERS in selected) {
        val existingKeys = if (conflictPolicy == ConflictPolicy.MERGE) {
            customModelMetadataStore.all().keys
        } else {
            emptySet()
        }
        meta.modelParameters.distinctBy { it.key }.forEach { dto ->
            // MERGE 只补充缺失的模型参数，已有自定义参数不被覆盖。
            if (dto.key in existingKeys) return@forEach
            customModelMetadataStore.put(dto.providerId ?: "", dto.id, dto.toModelMetadata())
            restoredModelParameters++
        }
        meta.modelReasoningEfforts.forEach { dto ->
            val (providerId, model) = dto.key.split(":", limit = 2).let { it[0] to (it.getOrNull(1) ?: "") }
            if (conflictPolicy == ConflictPolicy.MERGE &&
                modelReasoningEffortRepository.get(providerId, model) != null
            ) return@forEach
            modelReasoningEffortRepository.set(providerId, model, dto.effort)
        }
        val tierSnapshot = subagentTierSettingsRepository.snapshot()
        tierSnapshot.keys.forEach { tier ->
            val dto = meta.subagentTiers.firstOrNull { it.tier == tier.apiValue } ?: return@forEach
            val existing = tierSnapshot[tier]
            if (conflictPolicy == ConflictPolicy.MERGE &&
                existing != null &&
                (existing.providerId.isNotBlank() || existing.model.isNotBlank())
            ) return@forEach
            subagentTierSettingsRepository.setSelection(tier, dto.providerId, dto.model)
        }
    }
    restoreStage = context.getString(R.string.backup_restore_stage_skills)
    if (selected == null || RestoreCategory.SKILLS in selected) {
        val skillsDir = com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, SKILLS_DIR)
        meta.skills.distinctBy { it.path }.forEach { dto ->
            val target = safeRestoreTarget(skillsDir, dto.path.removePrefix("$SKILLS_DIR/")) ?: run { restoreFailures++; return@forEach }
            // MERGE 只补充缺失文件，已有技能文件不被覆盖。
            if (conflictPolicy == ConflictPolicy.MERGE &&
                (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath()))
            ) return@forEach
            runCatching { SecureFileIo.writeAtomically(target, dto.content) }
                .onSuccess { restoredSkills++ }.onFailure { restoreFailures++ }
        }
        // 禁用名单是状态变更而非补充：MERGE 时不把本地启用技能改成禁用。
        if (conflictPolicy != ConflictPolicy.MERGE) {
            meta.disabledSkills.forEach { name ->
                skillConfigRepository.setDisabled(name, true, SkillScope.GLOBAL)
            }
        }
    }
    restoreStage = context.getString(R.string.backup_restore_stage_prompts)
    if (selected == null || RestoreCategory.PROMPTS in selected) {
        val promptsDir = com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR)
        meta.promptFiles.distinctBy { it.path }.forEach { dto ->
            val target = safeRestoreTarget(promptsDir, dto.path) ?: run { restoreFailures++; return@forEach }
            if (conflictPolicy == ConflictPolicy.MERGE &&
                (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath()))
            ) return@forEach
            runCatching { SecureFileIo.writeAtomically(target, dto.content) }
                .onSuccess { restoredPrompts++ }.onFailure { restoreFailures++ }
        }
        val agentsDir = com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, AGENTS_DIR)
        meta.agentDefinitions.distinctBy { it.path }.forEach { dto ->
            val target = safeRestoreTarget(agentsDir, dto.path.removePrefix("$AGENTS_DIR/")) ?: run { restoreFailures++; return@forEach }
            if (conflictPolicy == ConflictPolicy.MERGE &&
                (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath()))
            ) return@forEach
            runCatching { SecureFileIo.writeAtomically(target, dto.content) }
                .onSuccess { restoredPrompts++ }.onFailure { restoreFailures++ }
        }
    }
    restoreStage = context.getString(R.string.backup_restore_stage_memory)
    restoredMemoryFiles = 0
    if (selected == null || RestoreCategory.MEMORY in selected) {
        // 只接受全局 `<名>.md` 与私有项目 `projects/<库>/<名>.md` 两种形态，
        // 其余路径一律拒绝落入记忆目录；合并策略下已有文件跳过不覆盖。
        val memoryDir = com.hulicode.core.security.HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, MEMORY_DIR)
        meta.memoryFiles.distinctBy { it.path }.forEach { dto ->
            val segments = dto.path.split('/')
            val shapeOk = when (segments.size) {
                1 -> segments[0].endsWith(".md", ignoreCase = true)
                3 -> segments[0] == "projects" &&
                    segments[2].endsWith(".md", ignoreCase = true)
                else -> false
            }
            if (!shapeOk || segments.any { it.isBlank() || it == "." || it == ".." }) {
                restoreFailures++
                return@forEach
            }
            val target = safeRestoreTarget(memoryDir, dto.path)
                ?: run { restoreFailures++; return@forEach }
            if (conflictPolicy == ConflictPolicy.MERGE &&
                (target.exists() ||
                    java.nio.file.Files.isSymbolicLink(target.toPath()))
            ) {
                return@forEach
            }
            runCatching {
                SecureFileIo.writeAtomically(
                    target, dto.content.toByteArray(Charsets.UTF_8), memoryDir
                )
            }.onSuccess { restoredMemoryFiles++ }
                .onFailure { restoreFailures++; FileLogger.w(TAG, "恢复记忆文件失败: ${it.message}") }
        }
        if (restoredMemoryFiles > 0) memoryRepository?.notifyExternalChange()
    }
    restoreStage = context.getString(R.string.backup_restore_stage_plugins)
    if (selected == null || RestoreCategory.PLUGINS in selected) {
        meta.plugins.distinctBy { it.id }.forEach { dto ->
            val installed = pluginManager.plugins.value.firstOrNull { it.id == dto.id }
            if (installed == null) return@forEach
            restoredPlugins++
            // 启停是状态变更：MERGE 时不切换本地插件启停状态。
            if (conflictPolicy != ConflictPolicy.MERGE &&
                installed.record.enabled != dto.enabled
            ) {
                pluginManager.setEnabled(dto.id, dto.enabled)
            }
        }
    }

    restoreStage = context.getString(R.string.backup_restore_stage_credentials)
    restoredGitCredentials = 0
    restoredGenericCredentials = 0
    if (selected == null || RestoreCategory.CREDENTIALS in selected) {
        meta.gitCredentials.distinctBy { it.id }.forEach { dto ->
            if (conflictPolicy == ConflictPolicy.MERGE &&
                credentialRepository.findById(dto.id) != null
            ) return@forEach
            runCatching { credentialRepository.save(dto.toDomain()) }
                .onSuccess { restoredGitCredentials++ }
                .onFailure { restoreFailures++; FileLogger.w(TAG, "恢复 Git 凭据失败: ${it.message}") }
        }
        meta.genericCredentials.distinctBy { it.id }.forEach { dto ->
            if (conflictPolicy == ConflictPolicy.MERGE &&
                genericCredentialRepository.findById(dto.id) != null
            ) return@forEach
            runCatching { genericCredentialRepository.save(dto.toDomain()) }
                .onSuccess { restoredGenericCredentials++ }
                .onFailure { restoreFailures++; FileLogger.w(TAG, "恢复通用凭证失败: ${it.message}") }
        }
        if (restoredGitCredentials > 0 || restoredGenericCredentials > 0) {
            FileLogger.i(TAG, "恢复凭证：Git $restoredGitCredentials 条，通用 $restoredGenericCredentials 条")
        }
    }

    // 新增数据段元数据：备份目标/SSH 指纹与私钥索引/IM 桥接/自动备份设置，
    // 以及导航栏风格与此前漏掉的通用设置键。
    extraCounts = restoreExtraSectionsMeta(meta, selected, conflictPolicy)
    restoreFailures += extraCounts.failures
    // 外观素材背景图登记（tar 阶段已落盘）；未勾外观素材时不登记。
    if (selected == null || RestoreCategory.APPEARANCE_ASSETS in selected) {
        pendingRestoredBackground?.let { file ->
            runCatching { backgroundSettingsRepository.restoreBackgroundImage(file) }
                .onFailure { restoreFailures++ }
        }
    }
    pendingRestoredBackground = null

    } catch (e: CancellationException) {
        throw e
    } catch (e: BackupImportException) {
        throw e
    } catch (e: Throwable) {
        e.rethrowIfFatalOrCancellation()
        FileLogger.e(TAG, "还原元数据段失败：阶段=$restoreStage", e)
        throw BackupImportException(
            context.getString(
                R.string.backup_restore_stage_failed,
                restoreStage,
                e.message ?: e::class.simpleName ?: ""
            ),
            e
        )
    }
    // 统计按实际写入计（上方各 restored* 计数器），不按 metadata 条数。
    return RestoreStats(
        providers = restoredProviders,
        remoteConnections = restoredRemoteConnections,
        remoteMounts = restoredRemoteMounts,
        mcpServers = restoredMcpServers,
        globalPermissionRules = restoredPermissionRules,
        modelParameters = restoredModelParameters,
        skills = restoredSkills,
        memoryFiles = restoredMemoryFiles,
        promptFiles = restoredPrompts,
        plugins = restoredPlugins,
        appSettingsRestored = restoredAppSettings,
        credentials = restoredGitCredentials + restoredGenericCredentials,
        gitCredentials = restoredGitCredentials,
        genericCredentials = restoredGenericCredentials,
        backupTargets = extraCounts.backupTargets,
        sshKeys = extraCounts.sshKeys,
        imBridgeAccounts = extraCounts.imBridgeAccounts,
        backupSettingsRestored = extraCounts.backupSettings,
        failures = restoreFailures
    )
}

/**
 * 还原单个工作区文件条目：`workspaces/<name>/<相对路径>`。
 * 仅处理勾选的工作区（[selectedWorkspaces] 非 null 时），且只允许写入内部工作区；本地无同名工作区时自动创建，
 * 避免新设备/重装后导入的工作区文件因找不到目标而丢失。
 */
internal suspend fun BackupManagerImpl.restoreWorkspaceEntry(
    tar: TarArchiveInputStream,
    entryName: String,
    selectedWorkspaces: Set<String>?,
    restoreMapping: MutableMap<String, Workspace>,
    journal: RestoreJournal? = null,
    conflictPolicy: ConflictPolicy = ConflictPolicy.OVERWRITE,
    isDirectory: Boolean = false,
    tarMode: Int = 0,
    metadata: BackupMetadata? = null
): RestoreStats {
    val segments = entryName.split("/", limit = 3)
    if (segments.size != 3) return RestoreStats(failures = 1)
    val wsName = segments[1]
    if (selectedWorkspaces != null && wsName !in selectedWorkspaces) return RestoreStats()

    // hooks 可执行、gitdir 指针可指向工作区外、凭据文件含明文令牌：
    // 恶意备份塞入也一律不写（与导出侧排除规则对称），计入失败数报告。
    val relParts = segments[2].split('/').filter { it.isNotEmpty() }
    if (com.hulicode.feature.backup.domain.BackupSecurity.isGitHooksPath(relParts) ||
        com.hulicode.feature.backup.domain.BackupSecurity.isGitDirPointerPath(relParts) ||
        relParts.lastOrNull() == ".git-credentials" || relParts.lastOrNull() == ".netrc"
    ) return RestoreStats(failures = 1)

    if (relParts.isEmpty() ||
        relParts.any { it == "." || it == ".." || it.contains('\\') }
    ) return RestoreStats(failures = 1)
    val ws = resolveWorkspaceForRestore(wsName, restoreMapping, metadata)
        ?: return RestoreStats(failures = 1)
    // 跨环境：目标是 SSH 远程工作区时经 SFTP 上传（本地备份 -> SSH 环境）。
    if (ws.type == WorkspaceType.REMOTE) {
        return restoreRemoteWorkspaceEntry(
            tar, ws, relParts, isDirectory, tarMode, journal, conflictPolicy
        )
    }
    if (isDirectory) {
        val dir = File(File(ws.path), segments[2].trimEnd('/'))
        if (!isPathInsideWorkspace(File(ws.path), segments[2].trimEnd('/'))) {
            return RestoreStats(failures = 1)
        }
        if (SecureFileIo.hasSymlinkComponent(File(ws.path), dir)) {
            return RestoreStats(failures = 1)
        }
        dir.mkdirs()
        return if (dir.isDirectory) RestoreStats() else RestoreStats(failures = 1)
    }

    val wsDir = File(ws.path)
    if (!isPathInsideWorkspace(wsDir, segments[2])) return RestoreStats(failures = 1)
    val target = File(wsDir, segments[2])
    // MERGE 只补充缺失文件：已有文件不被备份覆盖。
    if (conflictPolicy == ConflictPolicy.MERGE &&
        (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath()))
    ) return RestoreStats()
    // 目标路径任一组件是预埋符号链接时拒绝：跟随写入可覆盖工作区外宿主文件。
    if (SecureFileIo.hasSymlinkComponent(wsDir, target)) return RestoreStats(failures = 1)
    target.parentFile?.mkdirs()
    if (SecureFileIo.hasSymlinkComponent(wsDir, target)) return RestoreStats(failures = 1)
    if (journal != null && !journal.recordWorkspaceFile(target)) return RestoreStats(failures = 1)
    // 先写同目录随机临时文件再 rename，rename 不跟随目标链接；实际字节限量封顶。
    val parent = target.parentFile ?: return RestoreStats()
    val tmp = File.createTempFile(".hulicode-restore-", ".tmp", parent)
    try {
        if (BackupSecurity.isGitConfigPath(relParts)) {
            // .git/config 净化后落盘：远程 URL 令牌与 hooksPath 等可执行键不进工作区。
            val bytes = readEntryCapped(tar, 1024L * 1024)
            val sanitized = BackupSecurity.sanitizeGitConfig(bytes.toString(Charsets.UTF_8))
            FileOutputStream(tmp).use { out -> out.write(sanitized.toByteArray(Charsets.UTF_8)) }
        } else {
            FileOutputStream(tmp).use { out ->
                copyCapped(tar, out, BackupSecurity.MAX_TOTAL_BYTES)
            }
        }
        // 恢复可执行位（导出时 tar mode 已记录 0755；旧包无执行位
        // 则保持不可执行，与旧行为一致）。在 rename 前对 tmp 设置，
        // 内容与权限原子落位；.git/config 永不带执行位。
        val executable = !BackupSecurity.isGitConfigPath(relParts) &&
            tarMode and 0b001001001 != 0
        runCatching { tmp.setExecutable(executable, false) }
        try {
            java.nio.file.Files.move(
                tmp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) target.delete()
            if (!tmp.renameTo(target)) return RestoreStats()
        }
    } finally {
        if (tmp.exists()) secureDeleteTemp(tmp)
    }
    FileLogger.i(TAG, "恢复工作区文件：${ws.name}/${segments[2]}")
    return RestoreStats(workspaceFiles = 1)
}

/**
 * 按备份中的工作区名解析到目标工作区：优先复用本轮导入已解析的映射，其次复用本地同名内部工作区，
 * 都不存在则自动创建一个空内部工作区。工作区文件条目与会话共用同一映射，保证两者落到同一个工作区。
 */
internal suspend fun BackupManagerImpl.resolveWorkspaceForRestore(
    wsName: String,
    restoreMapping: MutableMap<String, Workspace>,
    metadata: BackupMetadata? = null
): Workspace? {
    restoreMapping[wsName]?.let { return it }
    val workspaces = workspaceRepository.workspaces.value
    val reservedNames = restoreMapping.values.map { it.name }.toSet()
    // 当前环境以激活后端为准：SSH 激活时工作区列表为远程，本地激活时为内部。
    // 跨环境还原落到当前环境同名工作区（SSH 备份->本地容器、本地备份->SSH），
    // 不再因类型不匹配把文件写进不存在的本地路径而全丢。
    val currentRemote = executionBackendRegistry.activeBackendId.value ==
        ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID ||
        workspaces.any { it.type == WorkspaceType.REMOTE }
    val wantedType = if (currentRemote) WorkspaceType.REMOTE else WorkspaceType.INTERNAL
    val existing = workspaces.firstOrNull {
        it.name == wsName && it.type == wantedType && it.name !in reservedNames
    } ?: workspaces.firstOrNull {
        it.name == wsName && it.type != WorkspaceType.EXTERNAL_LOCAL &&
            it.name !in reservedNames
    }
    val resolved = existing ?: run {
        val occupied = workspaces.map { it.name }.toSet() + reservedNames
        val targetName = uniqueName(wsName, occupied)
        workspaceRepository.createWorkspace(targetName) ?: return null
    }
    restoreMapping[wsName] = resolved
    FileLogger.i(TAG, "导入会话目标工作区：${resolved.name} -> ${resolved.path} (${resolved.type})")
    return resolved
}

internal suspend fun BackupManagerImpl.restoreSessionWorkspace(
    dto: ChatSessionDto,
    restoreMapping: MutableMap<String, Workspace>,
    metadata: BackupMetadata? = null
): ChatSessionDto {
    val sourceRef = dto.backendInstanceId?.let { instance -> dto.workspaceId?.let { WorkspaceRef(instance, it) } }
    val path = dto.workspacePath
    val name = path.trimEnd('/').substringAfterLast('/')
    val workspaces = workspaceRepository.workspaces.value
    val exact = sourceRef?.let { ref -> workspaces.firstOrNull { it.ref == ref } }
    val localBackend = ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
    val target = exact ?: if (sourceRef == null) {
        when {
            path.isBlank() -> workspaceRepository.activeWorkspace()
            workspaces.count { it.path == path } > 1 -> null
            else -> workspaces.singleOrNull { it.path == path }
                ?: name.takeIf { it.isNotBlank() }?.let { resolveWorkspaceForRestore(it, restoreMapping) }
        }
    } else if (name.isNotBlank() && shouldRemapSessionAcrossEnvironments(
            sourceInstanceId = sourceRef.backendInstanceId,
            metadata = metadata,
            currentRemote = executionBackendRegistry.activeBackendId.value ==
                ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID ||
                workspaces.any { it.type == WorkspaceType.REMOTE },
            currentInstanceIds = listOf(
                executionBackendRegistry.currentBackend().instanceId
            ) + workspaces.map { it.ref.backendInstanceId }
        )
    ) {
        // 跨环境（SSH<->本地容器）或同服务器换机 workspaceId 对不上：
        // 落到当前环境同名工作区，会话不再离线；文件随工作区段同名落位。
        workspaces.singleOrNull {
            it.path == path && it.type != WorkspaceType.EXTERNAL_LOCAL
        } ?: resolveWorkspaceForRestore(name, restoreMapping, metadata)
    } else {
        // 备份来源与当前同为 SSH 但身份对不上（另一台服务器）：保留离线，
        // 避免把会话误绑到同名但不同服务器的工作区。
        null
    }
    val keepRepoBinding = target != null &&
        isSessionRepoBindingValid(target, dto.id, dto.repoPath, dto.repoOwnerSessionId)
    // 单独导出/换机还原时旧 repoPath 是来源设备绝对路径，目标目录不存在会被判无效；
    // 与新建会话一致，在目标工作区自动创建会话专属仓库目录并重新绑定，
    // 不再让导入的根会话裸奔共享工作区。子代理会话不单独绑仓库。
    val boundRepoPath = when {
        keepRepoBinding -> dto.repoPath
        target != null && dto.parentId == null -> ensureSessionRepoDir(target, dto.id)
        else -> null
    }
    if (!keepRepoBinding && boundRepoPath != null) {
        FileLogger.i(TAG, "会话 ${dto.id} 已在目标工作区自动绑定会话仓库：$boundRepoPath")
    } else if (boundRepoPath == null &&
        (!dto.repoPath.isNullOrBlank() || !dto.repoOwnerSessionId.isNullOrBlank())
    ) {
        FileLogger.i(TAG, "会话 ${dto.id} 的会话仓库绑定在目标设备无效，已解除：${dto.repoPath}")
    }
    // 还原的会话一律降级 AUTO：聊天历史类别默认勾选且不高危，备份里的
    // mode/modeBeforePlan=AUTO 不能绕过应用设置 AUTO 的高危门控直接获得最高权限。
    val (safeMode, safeModeBeforePlan) = BackupSecurity.downgradeAutoMode(dto.mode, dto.modeBeforePlan)
    val safeDto = dto.copy(mode = safeMode, modeBeforePlan = safeModeBeforePlan)
    return target?.let { workspace ->
        safeDto.copy(
            workspacePath = workspace.path,
            backendInstanceId = workspace.ref.backendInstanceId,
            workspaceId = workspace.ref.workspaceId,
            // 原绑定有效则保留；无效/缺失时已在目标工作区自动建目录重新绑定（boundRepoPath）。
            repoPath = boundRepoPath,
            repoOwnerSessionId = if (boundRepoPath != null) dto.id else null,
            // 附加绑定只保留目标工作区内仍存在的目录；换机还原的旧绝对路径直接丢弃，
            // 不把会话误绑到目标设备上的无关目录。
            extraRepoPaths = dto.extraRepoPaths.filter { extra ->
                val root = workspace.path.trimEnd('/')
                val clean = extra.trim().trimEnd('/')
                clean != boundRepoPath && clean.startsWith("$root/") &&
                    runCatching { java.io.File(clean).isDirectory }.getOrDefault(false)
            }
        )
    } ?: safeDto.copy(repoPath = null, repoOwnerSessionId = null, extraRepoPaths = emptyList())
}

/**
 * 会话是否应跨环境重映射到当前环境同名工作区。
 * 来源与当前异类（SSH<->本地）时重映射；同为 SSH 时只有来源实例与
 * 当前任一实例的服务器身份（host/port/用户/远程根）一致才重映射，
 * 防误绑他服同名工作区。
 *
 * 注意 metadata.activeBackendId 只是通用后端 id（builtin:remote-ssh），
 * 不含服务器身份，此前拿它判同服务器恒为真；旧备份无身份信息时同样
 * fail-closed 保留离线，不再默认落位。
 */
internal fun shouldRemapSessionAcrossEnvironments(
    sourceInstanceId: String,
    metadata: BackupMetadata?,
    currentRemote: Boolean,
    currentInstanceIds: Collection<String> = emptyList()
): Boolean {
    val localBackend = ExecutionBackendRegistry.BUILTIN_LOCAL_PROOT_ID
    val sourceLocal = sourceInstanceId == localBackend ||
        sourceInstanceId.startsWith("$localBackend:")
    val sourceRemote = sourceInstanceId.startsWith(
        ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID
    )
    if (!sourceLocal && !sourceRemote) return false
    if (sourceLocal) return true // 本地会话：当前本地同名落位，当前 SSH 跨环境落位
    // SSH 来源：
    if (!currentRemote) return true // SSH 备份 -> 本地容器
    val sourceServer = sshServerIdentity(sourceInstanceId) ?: return false
    return currentInstanceIds.any { sshServerIdentity(it) == sourceServer }
}

/**
 * 从 SSH 后端实例 id 解析服务器身份：格式
 * `builtin:remote-ssh:<profileId>\0<host>\0<port>\0<user>\0<remoteRoot>`。
 * profileId 是本机配置 id、换机必变，不参与比较；host 大小写与远程根
 * 尾斜杠归一。解析不出（旧格式/未配置）返回 null。
 */
internal fun sshServerIdentity(instanceId: String): String? {
    val prefix = ExecutionBackendRegistry.BUILTIN_REMOTE_SSH_ID + ":"
    if (!instanceId.startsWith(prefix)) return null
    val parts = instanceId.removePrefix(prefix).split('\u0000')
    if (parts.size < 5) return null
    val host = parts[1].trim().lowercase()
    val port = parts[2].trim().toIntOrNull() ?: return null
    val user = parts[3].trim()
    val root = parts[4].trim().trimEnd('/').ifBlank { "/" }
    if (host.isEmpty() || user.isEmpty()) return null
    return listOf(host, port.toString(), user, root).joinToString("\u0000")
}

/**
 * 在目标工作区确保会话专属仓库目录存在并返回其路径（自动绑定用）。
 * 口径与 SessionRepoStore.create 一致：仅本地 proot 后端、非远程、可用工作区；
 * 目录名是会话 id 的安全化形式。已存在（含工作区文件先还原落位的仓库）直接复用，
 * 不清空其中文件。创建失败返回 null，调用方解除绑定而不是指向不存在的目录。
 */
internal fun ensureSessionRepoDir(workspace: Workspace, sessionId: String): String? {
    if (workspace.type == WorkspaceType.REMOTE) return null
    if (workspace.ref.backendInstanceId != "builtin:local-proot") return null
    if (!workspace.available) return null
    val safeId = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
    if (safeId.isBlank() || safeId == "." || safeId == "..") return null
    return runCatching {
        val workspaceDir = File(workspace.path)
        if (!workspaceDir.isDirectory ||
            java.nio.file.Files.isSymbolicLink(workspaceDir.toPath())
        ) return@runCatching null
        val repoRoot = File(workspaceDir, ".hulicode-session-repos")
        if (java.nio.file.Files.isSymbolicLink(repoRoot.toPath())) return@runCatching null
        val repoDir = File(repoRoot, safeId)
        if (java.nio.file.Files.isSymbolicLink(repoDir.toPath())) return@runCatching null
        if (!repoDir.exists() && !repoDir.mkdirs()) return@runCatching null
        if (repoDir.isDirectory) repoDir.absolutePath else null
    }.onFailure {
        FileLogger.w(TAG, "自动绑定会话仓库失败 session=$sessionId", it)
    }.getOrNull()
}

/**
 * 还原后的会话仓库绑定是否在目标设备有效：归属该会话，且位于目标工作区
 * `.hulicode-session-repos/` 下的一级真实目录。备份不单独迁移会话仓库目录，
 * 因此换设备或未带工作区文件时该目录不存在，原绑定判无效后由
 * [ensureSessionRepoDir] 在目标工作区重建并自动重新绑定。
 */
internal fun isSessionRepoBindingValid(
    workspace: Workspace,
    sessionId: String,
    repoPath: String?,
    repoOwnerSessionId: String?
): Boolean {
    if (repoPath.isNullOrBlank() || repoOwnerSessionId != sessionId) return false
    if (workspace.type == WorkspaceType.REMOTE) return false
    val root = runCatching { File(workspace.path).canonicalFile }.getOrNull() ?: return false
    val repoRoot = File(root, ".hulicode-session-repos").canonicalFile
    val repo = runCatching { File(repoPath).canonicalFile }.getOrNull() ?: return false
    if (repo.parentFile?.canonicalFile != repoRoot) return false
    return repo.isDirectory
}

/** 防路径穿越：工作区必须是本地目录，且相对路径规范化后仍位于其内。 */
internal fun BackupManagerImpl.isPathInsideWorkspace(wsDir: File, relPath: String): Boolean {
    if (!wsDir.isDirectory) return false
    val root = wsDir.canonicalPath
    val target = File(wsDir, relPath).canonicalPath
    return target == root || target.startsWith(root + File.separator)
}

/** 备份还原路径穿越防护：目标必须落在 [dir] 内，拒绝绝对路径与 `..` 逃逸。 */
internal fun safeRestoreTarget(dir: File, relative: String): File? {
    if (relative.isBlank() || File(relative).isAbsolute) return null
    if (relative.split('/', '\\').any { it == ".." }) return null
    val base = dir.canonicalFile
    val rawTarget = File(dir, relative)
    // 已存在组件含符号链接时拒绝（canonical 检查之外再防链接指向目录内其它位置冒充）。
    if (SecureFileIo.hasSymlinkComponent(dir.absoluteFile, rawTarget)) return null
    val target = File(base, relative).canonicalFile
    return target.takeIf { it.path.startsWith(base.path + File.separator) }
}
