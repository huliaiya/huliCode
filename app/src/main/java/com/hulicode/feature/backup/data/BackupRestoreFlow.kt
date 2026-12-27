package com.hulicode.feature.backup.data

import com.hulicode.R
import com.hulicode.core.security.SecureFileIo
import com.hulicode.core.util.FileLogger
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
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.TAG
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.WORKSPACE_PREFIX
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.AGENTS_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PROMPTS_CUSTOM_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.SKILLS_DIR

internal suspend fun BackupManagerImpl.importFromStream(
    input: InputStream,
    password: CharArray?,
    selected: Set<RestoreCategory>? = null,
    conflictPolicy: ConflictPolicy = ConflictPolicy.OVERWRITE,
    selectedWorkspaces: Set<String>? = null,
    onProgress: (Int) -> Unit = {}
): Result<RestoreStats> {
    val pw = password?.takeIf { it.isNotEmpty() }
    return withContext(Dispatchers.IO) {
        onProgress(0)
        FileLogger.i(TAG, "导入备份开始（${if (pw != null) "加密" else "明文"}${selected?.let { "，类别=${it.size}个" } ?: "，全量"}）")
        // 先物化（解密）到临时文件做两遍处理：第一遍扫描 tar 清单 + 校验 metadata，
        // 明文带凭证/密钥、总量超限、格式不符都在写任何数据前拒绝；第二遍才还原。
        var prepared: File? = null
        val outcome = runCatching {
            val file = prepareImportFile(input, pw)
            prepared = file
            val (meta, scan) = scanAndParseMetadata(file)
            if (pw == null && BackupSecurity.plaintextSecretsPresent(meta)) {
                throw BackupImportException(
                    context.getString(R.string.backup_plaintext_credentials_rejected)
                )
            }
            FileLogger.i(
                TAG,
                "备份清单扫描完成：条目=${scan.entryCount} 总量=${scan.totalBytes} " +
                    "工作区=${scan.workspaceFiles.size} 插件区段=${scan.pluginIds.size} 未知条目=${scan.unknownEntries}"
            )
            val snapshot = captureRollbackSnapshot()
            // 回滚日志：聊天三表与工作区文件在覆盖前记录原状，失败时一并退回
            // （此前回滚不覆盖聊天/工作区，半成品还原会残留）。
            val journal = RestoreJournal(
                File(context.cacheDir, "restore-journal-${System.nanoTime()}").apply { mkdirs() }
            )
            try {
                openTar(file.inputStream(), null).use { source ->
                    restoreFromTar(source.tar, selected, conflictPolicy, selectedWorkspaces, onProgress, journal)
                }
            } catch (e: Throwable) {
                val rolled = rollbackRestore(snapshot, journal)
                FileLogger.e(TAG, "导入失败，已回滚：$rolled", e)
                throw e
            } finally {
                runCatching { journal.dir.deleteRecursively() }
            }
        }
        prepared?.delete()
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
    val meta = metadata ?: throw BackupNotBackupException()
    return meta to scan
}

/** 还原前的回滚快照：数据库表与配置目录的高风险状态，失败时整体退回。 */
internal data class RollbackSnapshot(
    val providers: List<AIProviderEntity>,
    val remoteConnections: List<RemoteConnectionEntity>,
    val remoteMounts: List<RemoteMountEntity>,
    val mcpServers: List<McpServerConfig>,
    val permissionRules: List<PermissionRule>,
    val modelParameters: Map<String, ModelMetadata>,
    val skillsFiles: Map<String, String>,
    val promptFiles: Map<String, String>,
    val agentFiles: Map<String, String>,
    val gitCredentials: List<com.hulicode.feature.credentials.domain.model.GitCredential> = emptyList(),
    val genericCredentials: List<com.hulicode.feature.credentials.domain.model.GenericCredential> = emptyList(),
    /** 应用设置段快照（主题/字体/模式/同步等 restoreMeta 实际会改的字段）。 */
    val appSettingsMeta: BackupMetadata? = null,
    val disabledSkills: Set<String> = emptySet(),
    val pluginEnabled: Map<String, Boolean> = emptyMap()
)

internal suspend fun BackupManagerImpl.captureRollbackSnapshot(): RollbackSnapshot = RollbackSnapshot(
    providers = aiProviderDao.getAllProvidersOnce(),
    remoteConnections = remoteConnectionDao.getAllConnectionsOnce(),
    remoteMounts = remoteConnectionDao.getAllMountsOnce(),
    mcpServers = mcpConfigRepository.getGlobalServers(),
    permissionRules = permissionRulesRepository.getGlobalRulesOnce(),
    modelParameters = customModelMetadataStore.all(),
    skillsFiles = readConfigDirFiles(File(containerInstaller.hulicodeDir, SKILLS_DIR)),
    promptFiles = readConfigDirFiles(File(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR)),
    agentFiles = readConfigDirFiles(File(containerInstaller.hulicodeDir, AGENTS_DIR)),
    gitCredentials = credentialRepository.getAll().first(),
    genericCredentials = genericCredentialRepository.getAll().first(),
    appSettingsMeta = runCatching {
        buildMetadata(
            BackupOptions(
                providers = false, remoteConnections = false, chatHistory = false,
                mcpServers = false, permissionRules = false, appSettings = true,
                skills = false, prompts = false, plugins = false,
                modelParameters = false, includeSecrets = true
            )
        )
    }.getOrNull(),
    disabledSkills = skillConfigRepository.disabledNames(),
    pluginEnabled = pluginManager.plugins.value.associate { it.id to it.record.enabled }
)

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
    private var counter = 0

    fun recordWorkspaceFile(target: File) {
        val key = target.absolutePath
        if (key in workspaceFiles) return
        when {
            target.isFile && !java.nio.file.Files.isSymbolicLink(target.toPath()) -> {
                val copy = File(dir, "ws-${counter++}")
                runCatching {
                    target.inputStream().use { input ->
                        FileOutputStream(copy).use { output -> input.copyTo(output) }
                    }
                }.onSuccess { workspaceFiles[key] = copy }
                    .onFailure { runCatching { copy.delete() } }
            }
            !target.exists() && !java.nio.file.Files.isSymbolicLink(target.toPath()) ->
                workspaceFiles[key] = null
            // 目录/符号链接目标：还原写入会被拒绝或失败，无需记录。
            else -> Unit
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
    val rolled = mutableListOf<String>()
    runCatching {
        // 先删还原新增的供应商/连接/挂载，再写回快照（覆盖过的恢复原值）；
        // 只删快照 id 会把恶意备份新增的供应商留在库里继续外发。
        val providerSnapshotIds = snapshot.providers.map { it.id }.toSet()
        val addedProviders = aiProviderDao.getAllProvidersOnce()
            .map { it.id }.filter { it !in providerSnapshotIds }
        if (addedProviders.isNotEmpty()) aiProviderDao.deleteProviders(addedProviders)
        aiProviderDao.insertAllProviders(snapshot.providers)
        rolled += "供应商"
        val connectionSnapshotIds = snapshot.remoteConnections.map { it.id }.toSet()
        remoteConnectionDao.getAllConnectionsOnce()
            .filter { it.id !in connectionSnapshotIds }
            .forEach { runCatching { remoteConnectionDao.deleteConnection(it) } }
        remoteConnectionDao.insertAllConnections(snapshot.remoteConnections)
        val mountSnapshotIds = snapshot.remoteMounts.map { it.id }.toSet()
        remoteConnectionDao.getAllMountsOnce()
            .filter { it.id !in mountSnapshotIds }
            .forEach { runCatching { remoteConnectionDao.deleteMount(it) } }
        remoteConnectionDao.insertAllMounts(snapshot.remoteMounts)
        rolled += "远程连接"
        mcpConfigRepository.setGlobalServers(snapshot.mcpServers)
        mcpManager.reload()
        rolled += "MCP"
        permissionRulesRepository.setGlobalRules(snapshot.permissionRules)
        rolled += "授权规则"
        // 模型参数：删还原新增的键，再写回快照。
        customModelMetadataStore.all().keys
            .filter { it !in snapshot.modelParameters.keys }
            .forEach { key ->
                val parts = key.split(":", limit = 2)
                runCatching { customModelMetadataStore.remove(parts[0], parts.getOrNull(1) ?: "") }
            }
        snapshot.modelParameters.forEach { (key, metadata) ->
            val parts = key.split(":", limit = 2)
            customModelMetadataStore.put(parts[0], parts.getOrNull(1) ?: "", metadata)
        }
        rolled += "模型参数"
        writeConfigDirFiles(File(containerInstaller.hulicodeDir, SKILLS_DIR), snapshot.skillsFiles)
        writeConfigDirFiles(File(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR), snapshot.promptFiles)
        writeConfigDirFiles(File(containerInstaller.hulicodeDir, AGENTS_DIR), snapshot.agentFiles)
        rolled += "技能/提示词/子代理文件"
        // 凭证回滚：删掉还原新增的、写回快照原有（覆盖过的恢复原值）。
        val gitSnapshotIds = snapshot.gitCredentials.map { it.id }.toSet()
        credentialRepository.getAll().first()
            .filter { it.id !in gitSnapshotIds }
            .forEach { runCatching { credentialRepository.delete(it.id) } }
        snapshot.gitCredentials.forEach { runCatching { credentialRepository.save(it) } }
        val genericSnapshotIds = snapshot.genericCredentials.map { it.id }.toSet()
        genericCredentialRepository.getAll().first()
            .filter { it.id !in genericSnapshotIds }
            .forEach { runCatching { genericCredentialRepository.delete(it.id) } }
        snapshot.genericCredentials.forEach { runCatching { genericCredentialRepository.save(it) } }
        rolled += "凭证"
        snapshot.appSettingsMeta?.let { meta ->
            runCatching { restoreMeta(meta, selected = setOf(RestoreCategory.APP_SETTINGS)) }
            rolled += "应用设置"
        }
        // 禁用技能名单回滚：还原新增的禁用解除、快照原有的恢复禁用。
        val currentDisabled = skillConfigRepository.disabledNames()
        (currentDisabled - snapshot.disabledSkills).forEach {
            runCatching { skillConfigRepository.setDisabled(it, false, SkillScope.GLOBAL) }
        }
        snapshot.disabledSkills.forEach {
            runCatching { skillConfigRepository.setDisabled(it, true, SkillScope.GLOBAL) }
        }
        snapshot.pluginEnabled.forEach { (id, enabled) ->
            val current = pluginManager.plugins.value.firstOrNull { it.id == id }
            if (current != null && current.record.enabled != enabled) {
                runCatching { pluginManager.setEnabled(id, enabled) }
            }
        }
        rolled += "技能禁用/插件启停"
    }
    // 日志回滚独立执行：前段任一步失败也不能阻断聊天/工作区退回。
    runCatching {
        if (journal != null) {
            // 聊天三表：删还原新增行、写回被覆盖的原行。
            journal.priorMessages.filterValues { it == null }.keys.chunked(500).forEach { chunk ->
                runCatching { agentMessageDao.deleteByIds(chunk) }
            }
            journal.priorMessages.values.filterNotNull().chunked(500).forEach { chunk ->
                runCatching { agentMessageDao.insertAll(chunk) }
            }
            journal.priorTodos.filterValues { it == null }.keys.chunked(500).forEach { chunk ->
                runCatching { todoItemDao.deleteByIds(chunk) }
            }
            journal.priorTodos.values.filterNotNull().chunked(500).forEach { chunk ->
                runCatching { todoItemDao.upsertAll(chunk) }
            }
            journal.priorSessions.filterValues { it == null }.keys.chunked(500).forEach { chunk ->
                runCatching { chatSessionDao.deleteByIds(chunk) }
            }
            journal.priorSessions.values.filterNotNull().chunked(500).forEach { chunk ->
                runCatching { chatSessionDao.upsertAll(chunk) }
            }
            if (journal.priorSessions.isNotEmpty() || journal.priorMessages.isNotEmpty() ||
                journal.priorTodos.isNotEmpty()
            ) rolled += "聊天记录"
            // 工作区文件：删还原新增文件、写回原文件内容（流式复制+rename）。
            journal.workspaceFiles.forEach { (path, backup) ->
                runCatching {
                    val target = File(path)
                    if (backup == null) {
                        if (target.isFile || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                            target.delete()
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
                            if (tmp.exists()) tmp.delete()
                        }
                    }
                }
            }
            if (journal.workspaceFiles.isNotEmpty()) rolled += "工作区文件"
        }
    }
    return rolled.joinToString("、").ifBlank { "无（尚未写入）" }
}

internal fun readConfigDirFiles(dir: File): Map<String, String> {
    if (java.nio.file.Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory) return emptyMap()
    val result = mutableMapOf<String, String>()
    var totalBytes = 0L
    dir.walkTopDown()
        .onEnter { d -> !java.nio.file.Files.isSymbolicLink(d.toPath()) }
        .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        .forEach { file ->
            if (result.size >= BackupSecurity.MAX_CONFIG_FILES) return@forEach
            if (file.length() > BackupSecurity.MAX_CONFIG_FILE_BYTES) return@forEach
            val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@forEach
            totalBytes += content.toByteArray(Charsets.UTF_8).size
            if (totalBytes > BackupSecurity.MAX_CONFIG_TOTAL_BYTES) return@forEach
            result[file.relativeTo(dir).invariantSeparatorsPath] = content
        }
    return result
}

/**
 * 回滚配置目录到快照状态：删还原新增的文件、写回快照内容（空快照也要删新增）。
 * 写入走 [SecureFileIo] 且拒绝符号链接组件，防还原预埋链接把回滚写到宿主文件。
 */
internal fun writeConfigDirFiles(dir: File, files: Map<String, String>) {
    if (java.nio.file.Files.isSymbolicLink(dir.toPath())) return
    dir.mkdirs()
    // 删新增：当前目录里快照没有的普通文件/链接一律移除（链接只删链接本身）。
    if (dir.isDirectory) {
        dir.walkTopDown()
            .onEnter { d -> d == dir || !java.nio.file.Files.isSymbolicLink(d.toPath()) }
            .filter { it != dir && (it.isFile || java.nio.file.Files.isSymbolicLink(it.toPath())) }
            .forEach { file ->
                val rel = file.relativeTo(dir).invariantSeparatorsPath
                if (rel !in files) runCatching { file.delete() }
            }
    }
    files.forEach { (rel, content) ->
        val target = safeRestoreTarget(dir, rel) ?: return@forEach
        runCatching { SecureFileIo.writeAtomically(target, content) }
    }
}

internal suspend fun BackupManagerImpl.previewImportFromStream(
    input: InputStream,
    password: CharArray?,
    onProgress: (Int) -> Unit = {}
): Result<ImportPreview> {
    val pw = password?.takeIf { it.isNotEmpty() }
    return withContext(Dispatchers.IO) {
        onProgress(0)
        FileLogger.i(TAG, "导入预览开始（${if (pw != null) "加密" else "明文"}）")
        runCatching {
            openTar(input, pw).use { source ->
                var metadata: BackupMetadata? = null
                var legacySessionCount = 0
                var legacyMessageCount = 0
                val (rawScan, lineCounts) = scanTarEntries(source.tar, countJsonlLines = true) { name, bytes ->
                    metadata = if (name == FILE_LEGACY_SNAPSHOT) {
                        val snapshot = json.decodeFromString(
                            BackupSnapshot.serializer(), String(bytes, Charsets.UTF_8)
                        )
                        checkVersion(snapshot.schemaVersion)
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
                val meta = metadata ?: throw BackupNotBackupException()
                if (pw == null && BackupSecurity.plaintextSecretsPresent(meta)) {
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
                val workspaces = scan.workspaceFiles.entries
                    .sortedBy { it.key }
                    .map { WorkspaceBackupMeta(it.key, it.value) }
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
                    promptFileCount = meta.promptFiles.size,
                    pluginCount = maxOf(meta.plugins.size, scan.pluginIds.size),
                    includesAppSettings = meta.includesAppSettings,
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
                    hasAutoPermissionMode = BackupSecurity.hasAutoPermissionMode(meta)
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
 * 备份格式自洽校验。只做规模限量，不再按 includes*/strippedSecrets 自报标记拒绝：
 * 旧备份缺字段时 strippedSecrets 默认 true、includesCredentials 默认 false，
 * 加密且含凭证的合法备份会被误拒。明文带凭证/密钥的拦截由
 * [BackupSecurity.plaintextSecretsPresent] 按实际内容在导入/预览入口完成，
 * 加密备份则以口令解密成功为据，标记矛盾不构成拒绝理由。
 */
internal fun BackupManagerImpl.checkFormat(meta: BackupMetadata) {
    BackupSecurity.checkMetadataLimits(meta)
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
    when (e) {
        is BackupImportException -> throw e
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
            context.getString(R.string.backup_import_wrong_password_legacy),
            e
        )
        is CancellationException -> throw e
        is IllegalStateException -> throw e
        is IOException, is SerializationException -> throw BackupImportException(
            context.getString(R.string.backup_import_not_hulicode_backup_hint),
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
    journal: RestoreJournal? = null
): RestoreStats {
    val restoreMapping = mutableMapOf<String, Workspace>()
    val importedPlugins = mutableSetOf<String>()
    val pluginDirs = mutableMapOf<String, String?>()
    val pluginBytes = mutableMapOf<String, Long>()
    var metadata: BackupMetadata? = null
    var stats = RestoreStats()
    var workspaceTotal = 0
    var workspaceDone = 0
    var pluginEntries = 0
    val existingProviderIds = if (conflictPolicy == ConflictPolicy.MERGE) aiProviderDao.getAllProvidersOnce().map { it.id }.toSet() else emptySet()
    val existingConnectionIds = if (conflictPolicy == ConflictPolicy.MERGE) remoteConnectionDao.getAllConnectionsOnce().map { it.id }.toSet() else emptySet()
    val importChatHistory = selected == null || RestoreCategory.CHAT_HISTORY in selected
    val importProviders = selected == null || RestoreCategory.PROVIDERS in selected
    val importRemote = selected == null || RestoreCategory.REMOTE_CONNECTIONS in selected
    val importWorkspaceFiles = selected == null || RestoreCategory.WORKSPACE_FILES in selected
    val importPlugins = selected == null || RestoreCategory.PLUGINS in selected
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
            totalBytes += entry.size
            BackupSecurity.checkTarBudget(entryCount, totalBytes)
            when (entry.name) {
                FILE_LEGACY_SNAPSHOT -> {
                    if (entry.size > BackupSecurity.MAX_METADATA_BYTES) throw BackupCorruptedException()
                    if (metadata != null) throw BackupCorruptedException()
                    val plain = readEntryCapped(tar, BackupSecurity.MAX_METADATA_BYTES)
                    val snapshot = json.decodeFromString(BackupSnapshot.serializer(), String(plain, Charsets.UTF_8))
                    checkVersion(snapshot.schemaVersion)
                    checkFormat(snapshot.toMetadata())
                    val legacy = restoreLegacy(snapshot, selected, conflictPolicy, journal)
                    onProgress(100)
                    return legacy
                }
                FILE_METADATA -> {
                    if (entry.size > BackupSecurity.MAX_METADATA_BYTES) throw BackupCorruptedException()
                    if (metadata != null) throw BackupCorruptedException()
                    val plain = readEntryCapped(tar, BackupSecurity.MAX_METADATA_BYTES)
                    val meta = json.decodeFromString(BackupMetadata.serializer(), String(plain, Charsets.UTF_8))
                    checkVersion(meta.schemaVersion)
                    checkFormat(meta)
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
                    val count = restoreJsonl(tar, ChatSessionDto.serializer()) { dtos ->
                        val entities = dtos.map { dto ->
                            restoreSessionWorkspace(dto, restoreMapping).toEntity()
                        }
                        recordPriorSessions(journal, entities.map { it.id })
                        chatSessionDao.upsertAll(entities)
                    }
                    FileLogger.i(TAG, "恢复会话 $count 条")
                    stats += RestoreStats(chatSessions = count)
                    onProgress(15)
                }
                FILE_MESSAGES -> {
                    if (!importChatHistory) {
                        tar.skipEntryBytes()
                        entry = tar.nextEntry
                        continue
                    }
                    val count = restoreJsonl(tar, AgentMessageDto.serializer()) { dtos ->
                        val entities = dtos.map { it.toEntity() }
                        recordPriorMessages(journal, entities.map { it.id })
                        agentMessageDao.insertAll(entities)
                    }
                    FileLogger.i(TAG, "恢复消息 $count 条")
                    stats += RestoreStats(agentMessages = count)
                    onProgress(35)
                }
                FILE_TODOS -> {
                    if (!importChatHistory) {
                        tar.skipEntryBytes()
                        entry = tar.nextEntry
                        continue
                    }
                    val count = restoreJsonl(tar, TodoItemDto.serializer()) { dtos ->
                        val entities = dtos.map { it.toEntity() }
                        recordPriorTodos(journal, entities.map { it.id })
                        todoItemDao.upsertAll(entities)
                    }
                    FileLogger.i(TAG, "恢复待办 $count 条")
                    stats += RestoreStats(todoItems = count)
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
                            val delta = restoreWorkspaceEntry(tar, entry.name, selectedWorkspaces, restoreMapping, journal)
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
                            restorePluginEntry(tar, entry, importedPlugins, pluginDirs, pluginBytes)
                            pluginEntries++
                            onProgress((80 + pluginEntries.coerceAtMost(10)).coerceAtMost(90))
                        }
                    }
                }
            }
            entry = tar.nextEntry
        }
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

/** 逐行解析 jsonl 条目，每 [PAGE_SIZE] 条回调一次批量插入；返回该文件的总条数。 */
internal suspend fun <T> BackupManagerImpl.restoreJsonl(tar: TarArchiveInputStream, serializer: KSerializer<T>, insert: suspend (List<T>) -> Unit): Int {
    val buffer = ByteArray(64 * 1024)
    val line = ByteArrayOutputStream(16 * 1024)
    val batch = ArrayList<T>(PAGE_SIZE)
    var count = 0
    var rows = 0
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
                    if (++rows > BackupSecurity.MAX_JSONL_ROWS) throw BackupCorruptedException()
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
        if (++rows > BackupSecurity.MAX_JSONL_ROWS) throw BackupCorruptedException()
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
    if (snapshot.chatSessions.isNotEmpty()) {
        // 按备份中的工作区路径逐个解析到目标工作区（不存在则自动创建空工作区），不再全部塞进当前工作区。
        val restoreMapping = mutableMapOf<String, Workspace>()
        val entities = snapshot.chatSessions.map {
            restoreSessionWorkspace(it, restoreMapping).toEntity()
        }
        recordPriorSessions(journal, entities.map { it.id })
        chatSessionDao.upsertAll(entities)
    }
    if (snapshot.agentMessages.isNotEmpty()) {
        val entities = snapshot.agentMessages.map { it.toEntity() }
        recordPriorMessages(journal, entities.map { it.id })
        agentMessageDao.insertAll(entities)
    }
    if (snapshot.todoItems.isNotEmpty()) {
        val entities = snapshot.todoItems.map { it.toEntity() }
        recordPriorTodos(journal, entities.map { it.id })
        todoItemDao.upsertAll(entities)
    }
    return stats + RestoreStats(
        chatSessions = snapshot.chatSessions.size,
        agentMessages = snapshot.agentMessages.size,
        todoItems = snapshot.todoItems.size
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
    val importProviders = selected == null || RestoreCategory.PROVIDERS in selected
    if (importProviders && meta.providers.isNotEmpty()) {
        val providers = if (conflictPolicy == ConflictPolicy.MERGE) {
            meta.providers.filter { it.id !in existingProviderIds }
        } else {
            meta.providers
        }
        aiProviderDao.insertAllProviders(providers.map { it.toEntity(aiProviderDao.getProviderById(it.id)) })
    }
    val importRemote = selected == null || RestoreCategory.REMOTE_CONNECTIONS in selected
    if (importRemote && meta.remoteConnections.isNotEmpty()) {
        val connections = if (conflictPolicy == ConflictPolicy.MERGE) {
            meta.remoteConnections.filter { it.id !in existingConnectionIds }
        } else {
            meta.remoteConnections
        }
        remoteConnectionDao.insertAllConnections(connections.mapNotNull { it.toEntity(remoteConnectionDao.getConnectionById(it.id)) })
    }
    if (importRemote && meta.remoteMounts.isNotEmpty()) {
        // 指向已移除协议（旧版本的本地通道）的挂载一并跳过，避免外键约束失败。
        val connectionIds = remoteConnectionDao.getAllConnectionsOnce().map { it.id }.toSet()
        remoteConnectionDao.insertAllMounts(
            meta.remoteMounts.map { it.toEntity() }.filter { it.connectionId in connectionIds }
        )
    }
    val importMcp = selected == null || RestoreCategory.MCP_SERVERS in selected
    if (importMcp && meta.mcpServers.isNotEmpty()) {
        // 还原的 MCP 一律禁用：stdio command 不得因还原备份被 reload 自动执行，用户手动启用。
        mcpConfigRepository.setGlobalServers(BackupSecurity.disableRestoredMcpServers(meta.mcpServers))
        mcpManager.reload()
    }
    val importRules = selected == null || RestoreCategory.PERMISSION_RULES in selected
    if (importRules && meta.globalPermissionRules.isNotEmpty()) {
        permissionRulesRepository.setGlobalRules(meta.globalPermissionRules)
    }
    if (selected == null || RestoreCategory.APP_SETTINGS in selected) {
        meta.themeMode?.let { themeSettingsRepository.restore(it) }
        themeSettingsRepository.restoreColors(meta.themePresetId, meta.dynamicColorEnabled)
        fontSettingsRepository.restore(
            com.hulicode.feature.settings.domain.model.FontSettings(
                mode = runCatching {
                    com.hulicode.feature.settings.domain.model.FontMode.valueOf(meta.fontMode ?: "")
                }.getOrDefault(com.hulicode.feature.settings.domain.model.FontMode.SYSTEM),
                fontScale = meta.fontScale,
                lineHeightScale = meta.fontLineHeightScale
            )
        )
        keepaliveSettingsRepository.restore(meta.keepaliveEnabled)
        liveNotificationSettingsRepository.restore(meta.liveNotificationEnabled)
        approvalNotificationSettingsRepository.restore(meta.approvalNotificationEnabled)
        screenOnSettingsRepository.restore(meta.screenOnEnabled)
        agentSoundSettingsRepository.restore(meta.agentSoundEnabled)
        generalSettingsRepository.restoreAutoRemoveStaleModels(meta.autoRemoveStaleModels)
        generalSettingsRepository.restoreStartupSessionMode(meta.startupSessionMode)
        generalSettingsRepository.restoreDefaultSessionMode(meta.defaultSessionMode)
        generalSettingsRepository.restoreFirstByteTimeoutSec(meta.firstByteTimeoutSec)
        generalSettingsRepository.restoreStreamIdleTimeoutSec(meta.streamIdleTimeoutSec)
        generalSettingsRepository.restoreMaxNetworkRetries(meta.maxNetworkRetries)
        generalSettingsRepository.restoreRetryBaseDelaySec(meta.retryBaseDelaySec)
        generalSettingsRepository.restoreRetryMaxDelaySec(meta.retryMaxDelaySec)
        generalSettingsRepository.restoreEnterToSend(meta.enterToSend)
        generalSettingsRepository.restoreCompactionThresholdPercent(meta.compactionThresholdPercent)
        generalSettingsRepository.restoreSendFileMaxSizeMb(meta.sendFileMaxSizeMb)
        generalSettingsRepository.restoreDeleteExternalWorkspaceSessions(meta.deleteExternalWorkspaceSessions)
        logSettingsRepository.restore(meta.logLevel)
        if (meta.visionProviderId.isNotBlank() || meta.visionModel.isNotBlank()) {
            visionModelSettingsRepository.setVisionModel(meta.visionProviderId, meta.visionModel)
        }
        if (meta.compactionProviderId.isNotBlank() || meta.compactionModel.isNotBlank()) {
            compactionModelSettingsRepository.setCompactionModel(meta.compactionProviderId, meta.compactionModel)
        }
        meta.syncSettings?.let { syncSettingsRepository.restore(it) }
    }
    if (selected == null || RestoreCategory.MODEL_PARAMETERS in selected) {
        meta.modelParameters.forEach { dto ->
            customModelMetadataStore.put(dto.providerId ?: "", dto.id, dto.toModelMetadata())
        }
        meta.modelReasoningEfforts.forEach { dto ->
            val (providerId, model) = dto.key.split(":", limit = 2).let { it[0] to (it.getOrNull(1) ?: "") }
            modelReasoningEffortRepository.set(providerId, model, dto.effort)
        }
        subagentTierSettingsRepository.snapshot().keys.forEach { tier ->
            val dto = meta.subagentTiers.firstOrNull { it.tier == tier.apiValue } ?: return@forEach
            subagentTierSettingsRepository.setSelection(tier, dto.providerId, dto.model)
        }
    }
    if (selected == null || RestoreCategory.SKILLS in selected) {
        val skillsDir = File(containerInstaller.hulicodeDir, SKILLS_DIR)
        meta.skills.forEach { dto ->
            val target = safeRestoreTarget(skillsDir, dto.path.removePrefix("$SKILLS_DIR/")) ?: return@forEach
            runCatching { SecureFileIo.writeAtomically(target, dto.content) }
        }
        meta.disabledSkills.forEach { name -> skillConfigRepository.setDisabled(name, true, SkillScope.GLOBAL) }    }
    if (selected == null || RestoreCategory.PROMPTS in selected) {
        val promptsDir = File(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR)
        meta.promptFiles.forEach { dto ->
            val target = safeRestoreTarget(promptsDir, dto.path) ?: return@forEach
            runCatching { SecureFileIo.writeAtomically(target, dto.content) }
        }
        val agentsDir = File(containerInstaller.hulicodeDir, AGENTS_DIR)
        meta.agentDefinitions.forEach { dto ->
            val target = safeRestoreTarget(agentsDir, dto.path.removePrefix("$AGENTS_DIR/")) ?: return@forEach
            runCatching { SecureFileIo.writeAtomically(target, dto.content) }
        }
    }
    if (selected == null || RestoreCategory.PLUGINS in selected) {
        meta.plugins.forEach { dto ->
            val installed = pluginManager.plugins.value.firstOrNull { it.id == dto.id }
            if (installed == null) return@forEach
            if (installed.record.enabled != dto.enabled) {
                pluginManager.setEnabled(dto.id, dto.enabled)
            }
        }
    }

    var restoredGitCredentials = 0
    var restoredGenericCredentials = 0
    if (selected == null || RestoreCategory.CREDENTIALS in selected) {
        meta.gitCredentials.forEach { dto ->
            if (conflictPolicy == ConflictPolicy.MERGE &&
                credentialRepository.findById(dto.id) != null
            ) return@forEach
            runCatching { credentialRepository.save(dto.toDomain()) }
                .onSuccess { restoredGitCredentials++ }
                .onFailure { FileLogger.w(TAG, "恢复 Git 凭据失败: ${it.message}") }
        }
        meta.genericCredentials.forEach { dto ->
            if (conflictPolicy == ConflictPolicy.MERGE &&
                genericCredentialRepository.findById(dto.id) != null
            ) return@forEach
            runCatching { genericCredentialRepository.save(dto.toDomain()) }
                .onSuccess { restoredGenericCredentials++ }
                .onFailure { FileLogger.w(TAG, "恢复通用凭证失败: ${it.message}") }
        }
        if (restoredGitCredentials > 0 || restoredGenericCredentials > 0) {
            FileLogger.i(TAG, "恢复凭证：Git $restoredGitCredentials 条，通用 $restoredGenericCredentials 条")
        }
    }

    fun countIf(category: RestoreCategory, count: Int): Int =
        if (selected == null || category in selected) count else 0
    return RestoreStats(
        providers = countIf(RestoreCategory.PROVIDERS, meta.providers.size),
        remoteConnections = countIf(RestoreCategory.REMOTE_CONNECTIONS, meta.remoteConnections.size),
        remoteMounts = countIf(RestoreCategory.REMOTE_CONNECTIONS, meta.remoteMounts.size),
        mcpServers = countIf(RestoreCategory.MCP_SERVERS, meta.mcpServers.size),
        globalPermissionRules = countIf(RestoreCategory.PERMISSION_RULES, meta.globalPermissionRules.size),
        modelParameters = countIf(RestoreCategory.MODEL_PARAMETERS, meta.modelParameters.size),
        skills = countIf(RestoreCategory.SKILLS, meta.skills.size),
        promptFiles = countIf(RestoreCategory.PROMPTS, meta.promptFiles.size),
        plugins = countIf(RestoreCategory.PLUGINS, meta.plugins.size),
        appSettingsRestored = if (meta.includesAppSettings &&
            (selected == null || RestoreCategory.APP_SETTINGS in selected)
        ) 1 else 0,
        credentials = restoredGitCredentials + restoredGenericCredentials,
        gitCredentials = restoredGitCredentials,
        genericCredentials = restoredGenericCredentials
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
    journal: RestoreJournal? = null
): RestoreStats {
    val segments = entryName.split("/", limit = 3)
    if (segments.size != 3) return RestoreStats()
    val wsName = segments[1]
    if (selectedWorkspaces != null && wsName !in selectedWorkspaces) return RestoreStats()

    val ws = resolveWorkspaceForRestore(wsName, restoreMapping) ?: return RestoreStats()

    val wsDir = File(ws.path)
    if (!isPathInsideWorkspace(wsDir, segments[2])) return RestoreStats()
    val target = File(wsDir, segments[2])
    // 目标路径任一组件是预埋符号链接时拒绝：跟随写入可覆盖工作区外宿主文件。
    if (SecureFileIo.hasSymlinkComponent(wsDir, target)) return RestoreStats()
    target.parentFile?.mkdirs()
    if (SecureFileIo.hasSymlinkComponent(wsDir, target)) return RestoreStats()
    journal?.recordWorkspaceFile(target)
    // 先写同目录随机临时文件再 rename，rename 不跟随目标链接；实际字节限量封顶。
    val parent = target.parentFile ?: return RestoreStats()
    val tmp = File.createTempFile(".hulicode-restore-", ".tmp", parent)
    try {
        FileOutputStream(tmp).use { out ->
            copyCapped(tar, out, BackupSecurity.MAX_TOTAL_BYTES)
        }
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
        if (tmp.exists()) tmp.delete()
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
    restoreMapping: MutableMap<String, Workspace>
): Workspace? {
    restoreMapping[wsName]?.let { return it }
    val reservedNames = restoreMapping.values.map { it.name }.toSet()
    val existing = workspaceRepository.workspaces.value.firstOrNull {
        it.name == wsName && it.type == WorkspaceType.INTERNAL && it.name !in reservedNames
    }
    val resolved = existing ?: run {
        val occupied = workspaceRepository.workspaces.value.map { it.name }.toSet() + reservedNames
        val targetName = uniqueName(wsName, occupied)
        workspaceRepository.createWorkspace(targetName) ?: return null
    }
    restoreMapping[wsName] = resolved
    FileLogger.i(TAG, "导入会话目标工作区：${resolved.name} -> ${resolved.path}")
    return resolved
}

internal suspend fun BackupManagerImpl.restoreSessionWorkspace(
    dto: ChatSessionDto,
    restoreMapping: MutableMap<String, Workspace>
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
    } else if ((sourceRef.backendInstanceId == localBackend || sourceRef.backendInstanceId.startsWith("$localBackend:")) &&
        workspaces.any { it.backendId == localBackend } && name.isNotBlank()
    ) {
        workspaces.singleOrNull { it.path == path } ?: resolveWorkspaceForRestore(name, restoreMapping)
    } else {
        // 同路径可能来自另一台 SSH 服务器；没有原身份时保留为离线会话。
        null
    }
    val keepRepoBinding = target != null &&
        isSessionRepoBindingValid(target, dto.id, dto.repoPath, dto.repoOwnerSessionId)
    if (!keepRepoBinding && (!dto.repoPath.isNullOrBlank() || !dto.repoOwnerSessionId.isNullOrBlank())) {
        FileLogger.i(TAG, "会话 ${dto.id} 的会话仓库绑定在目标设备无效，已解除：${dto.repoPath}")
    }
    // 还原的会话一律降级 AUTO：聊天历史类别默认勾选且不高危，备份里的
    // mode/modeBeforePlan=AUTO 不能绕过应用设置 AUTO 的高危门控直接获得最高权限。
    val safeDto = dto.copy(
        mode = if (dto.mode.equals("AUTO", ignoreCase = true)) "BUILD" else dto.mode,
        modeBeforePlan = dto.modeBeforePlan?.takeUnless { it.equals("AUTO", ignoreCase = true) }
    )
    return target?.let {
        safeDto.copy(
            workspacePath = it.path,
            backendInstanceId = it.ref.backendInstanceId,
            workspaceId = it.ref.workspaceId,
            // 仅当目标工作区的会话仓库目录真实存在且归属一致时保留绑定；换机/路径无效时解除，避免误删目标目录。
            repoPath = if (keepRepoBinding) dto.repoPath else null,
            repoOwnerSessionId = if (keepRepoBinding) dto.repoOwnerSessionId else null
        )
    } ?: safeDto.copy(repoPath = null, repoOwnerSessionId = null)
}

/**
 * 还原后的会话仓库绑定是否在目标设备有效：归属该会话，且位于目标工作区
 * `.hulicode-session-repos/` 下的一级真实目录。备份不单独迁移会话仓库目录，
 * 因此换设备或未带工作区文件时该目录不存在，绑定会被解除。
 */
internal fun isSessionRepoBindingValid(
    workspace: Workspace,
    sessionId: String,
    repoPath: String?,
    repoOwnerSessionId: String?
): Boolean {
    if (repoPath.isNullOrBlank() || repoOwnerSessionId != sessionId) return false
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
