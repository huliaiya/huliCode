package com.hulicode.feature.backup.data

import com.hulicode.R
import com.hulicode.core.util.GitIgnoreMatcher
import com.hulicode.feature.backup.domain.AgentMessageDto
import com.hulicode.feature.backup.domain.BackupCrypto
import com.hulicode.feature.backup.domain.BackupExportSelfCheckException
import com.hulicode.feature.backup.domain.BackupMetadata
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.backup.domain.PushNotificationConfigDto
import com.hulicode.feature.backup.domain.BackupOptions
import com.hulicode.feature.backup.domain.ChatSessionDto
import com.hulicode.feature.backup.domain.ModelParameterDto
import com.hulicode.feature.backup.domain.GitCredentialDto
import com.hulicode.feature.backup.domain.PromptFileDto
import com.hulicode.feature.backup.domain.PluginConfigDto
import com.hulicode.feature.backup.domain.SkillFileDto
import com.hulicode.feature.backup.domain.TodoItemDto
import com.hulicode.feature.backup.domain.WorkspaceBackupMeta
import com.hulicode.feature.backup.domain.BACKUP_FORMAT_VERSION
import com.hulicode.feature.backup.domain.ContainerConfigDto
import com.hulicode.feature.backup.domain.ProxyConfigDto
import com.hulicode.feature.backup.data.toParameterDto
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.execution.domain.ExecutionModeStore
import com.hulicode.feature.plugin.domain.PluginManager
import com.hulicode.feature.plugin.runtime.PluginBackupArchiveService
import com.hulicode.feature.settings.data.local.CustomModelMetadataStore
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
import com.hulicode.feature.settings.data.repository.LanguageSettingsRepository
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.ToolSafetySettingsRepository
import com.hulicode.feature.settings.data.repository.UpdateCheckSettingsRepository
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PROMPTS_CUSTOM_DIR
import com.hulicode.feature.agent.data.repository.DefaultModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ImageGenModelSettingsRepository
import com.hulicode.feature.agent.data.repository.ModelReasoningEffortRepository
import com.hulicode.feature.agent.data.repository.SubagentTierSettingsRepository
import com.hulicode.feature.agent.data.repository.TitleModelSettingsRepository
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.modelMetadataKey
import com.hulicode.core.workspace.model.Workspace
import com.hulicode.core.workspace.model.WorkspaceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_MESSAGES
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_METADATA
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_SESSIONS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.FILE_TODOS
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.PAGE_SIZE
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.SKILLS_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.MEMORY_DIR
import com.hulicode.feature.backup.data.BackupManagerImpl.Companion.AGENTS_DIR

internal suspend fun BackupManagerImpl.exportToOutput(
    password: CharArray?,
    options: BackupOptions,
    output: OutputStream,
    pluginIds: Set<String>,
    onProgress: (Int) -> Unit = {}
) {
    withContext(Dispatchers.IO) {
        cleanupStaleBackupTemps()
        onProgress(0)
        val pw = password?.takeIf { it.isNotEmpty() }
        if (pw == null && options.includeSecrets) {
            throw IllegalArgumentException(context.getString(R.string.backup_secrets_require_password))
        }
        if (pw == null && options.includeCredentials) {
            throw IllegalArgumentException(context.getString(R.string.backup_credentials_require_password))
        }
        // 插件数据区段内容由插件自定、可能含令牌/密钥，宿主无法逐项剥离：
        // 明文导出一律拒绝带插件区段，必须设口令加密。
        if (pw == null && pluginIds.isNotEmpty()) {
            throw IllegalArgumentException(context.getString(R.string.backup_plugin_data_require_password))
        }
        if (pw != null && !BackupSecurity.isValidExportPassword(pw)) {
            throw IllegalArgumentException(
                context.getString(
                    R.string.backup_password_too_short,
                    BackupSecurity.MIN_EXPORT_PASSWORD_LENGTH
                )
            )
        }
        val sections = pluginArchive.prepareExport(pluginIds)
        try {
            if (pw == null) {
                val plainTemp = createTempFile()
                try {
                    FileOutputStream(plainTemp).use { writeTarGz(it, options, sections, onProgress, plaintextExport = true) }
                    FileInputStream(plainTemp).use { it.copyTo(output) }
                    output.flush()
                } finally { deleteTempSecurely(plainTemp) }
                onProgress(100)
                return@withContext
            }
            val plainTemp = createTempFile()
            val encryptedTemp = createTempFile()
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                FileOutputStream(plainTemp).use { file ->
                    val digestOut = DigestOutputStream(file, digest)
                    writeTarGz(digestOut, options, sections, onProgress = { progress -> onProgress(progress * 75 / 100) })
                    digestOut.flush()
                }
                val totalBytes = plainTemp.length()
                val plaintextSha256 = digest.digest()
                FileOutputStream(encryptedTemp).buffered().use { encOut ->
                    FileInputStream(plainTemp).buffered().use { plainIn ->
                        BackupCrypto.encryptStream(
                            input = plainIn,
                            output = encOut,
                            password = pw,
                            totalBytes = totalBytes,
                            plaintextSha256 = plaintextSha256,
                            onProgress = { progress -> onProgress(75 + progress * 15 / 100) }
                        )
                    }
                }
                // SAF 输出流不可回读：先把加密结果落到临时文件，回读自检通过后才写入调用方 output。
                try {
                    FileInputStream(encryptedTemp).buffered().use { encIn ->
                        BackupCrypto.verifyEncryptedBackup(encIn, pw, totalBytes, plaintextSha256)
                    }
                } catch (e: Exception) {
                    throw BackupExportSelfCheckException(
                        context.getString(R.string.backup_export_self_check_failed),
                        e
                    )
                }
                onProgress(95)
                FileInputStream(encryptedTemp).buffered().use { it.copyTo(output) }
                output.flush()
                onProgress(100)
            } finally {
                deleteTempSecurely(plainTemp)
                deleteTempSecurely(encryptedTemp)
            }
        } finally {
            pluginArchive.cleanupExport(sections)
        }
    }
}

internal suspend fun BackupManagerImpl.exportSessionToOutput(sessionId: String, output: OutputStream) {
    withContext(Dispatchers.IO) {
        val session = chatSessionDao.getById(sessionId) ?: error("Session not found: $sessionId")
        val temp = createTempFile()
        try {
            FileOutputStream(temp).use { fos ->
                GzipCompressorOutputStream(fos).use { gz ->
                    TarArchiveOutputStream(gz).use { tar ->
                        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                        writeMetadataEntry(tar, BackupMetadata(
                            schemaVersion = currentSchemaVersion(),
                            appVersion = appVersionName(),
                            createdAt = System.currentTimeMillis()
                        ))
                        writeJsonlFileEntry(tar, FILE_SESSIONS) { writer ->
                            // 单会话导出恒为明文：聊天脱敏后写出，密钥不随导出外带。
                            writer.writeLine(json.encodeToString(ChatSessionDto.serializer(), BackupSecurity.redactSessionForPlaintext(session.toDto())))
                        }
                        writeJsonlFileEntry(tar, FILE_MESSAGES) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = agentMessageDao.getPageBySessionAfter(sessionId, lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(AgentMessageDto.serializer(), BackupSecurity.redactMessageForPlaintext(it.toDto()))) }
                                lastTs = batch.last().timestamp
                                lastId = batch.last().id
                            }
                        }
                        writeJsonlFileEntry(tar, FILE_TODOS) { writer ->
                            var lastTs = 0L
                            var lastId = ""
                            while (true) {
                                val batch = todoItemDao.getBySessionPageAfter(sessionId, lastTs, lastId, PAGE_SIZE)
                                if (batch.isEmpty()) break
                                batch.forEach { writer.writeLine(json.encodeToString(TodoItemDto.serializer(), BackupSecurity.redactTodoForPlaintext(it.toDto()))) }
                                lastTs = batch.last().createdAt
                                lastId = batch.last().id
                            }
                        }
                    }
                }
            }
            FileInputStream(temp).use { it.copyTo(output) }
        } finally {
            deleteTempSecurely(temp)
        }
    }
}

// ── 导出辅助 ──────────────────────────────────────────────

internal suspend fun BackupManagerImpl.writeTarGz(
    output: OutputStream,
    options: BackupOptions,
    pluginSections: List<PluginBackupArchiveService.Section>,
    onProgress: (Int) -> Unit = {},
    plaintextExport: Boolean = false
) {
    val stream = object : FilterOutputStream(output) {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            out.write(bytes, offset, length)
        }

        override fun close() {
            flush()
        }
    }
    stream.buffered().use { fos ->
        GzipCompressorOutputStream(fos).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                val built = buildMetadata(options)
                // 明文导出：skills/prompts/memory 正文先脱敏再写出；
                // 其余类别的密钥残留复扫命中仍直接拒绝，要求设口令加密。
                val metadata = if (plaintextExport) {
                    BackupSecurity.redactConfigFilesForPlaintext(built)
                } else {
                    built
                }
                if (plaintextExport && BackupSecurity.plaintextSecretsPresent(metadata)) {
                    throw IllegalArgumentException(
                        context.getString(R.string.backup_plaintext_export_secrets)
                    )
                }
                if (plaintextExport && options.workspaceFiles && workspaceSecretsPresent()) {
                    throw IllegalArgumentException(
                        context.getString(R.string.backup_plaintext_export_secrets)
                    )
                }
                writeMetadataEntry(tar, metadata)
                onProgress(5)
                if (options.workspaceFiles) {
                    writeWorkspaceEntries(tar, metadata.workspaces.sumOf { it.fileCount }, onProgress)
                } else {
                    onProgress(35)
                }
                if (options.chatHistory) {
                    writeJsonlFileEntry(tar, FILE_SESSIONS) { writer ->
                        var lastTs = 0L
                        var lastId = ""
                        while (true) {
                            val batch = chatSessionDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                            if (batch.isEmpty()) break
                            batch.forEach {
                                val dto = it.toDto()
                                writer.writeLine(json.encodeToString(ChatSessionDto.serializer(), if (plaintextExport) BackupSecurity.redactSessionForPlaintext(dto) else dto))
                            }
                            lastTs = batch.last().updatedAt
                            lastId = batch.last().id
                        }
                    }
                    onProgress(45)
                    writeJsonlFileEntry(tar, FILE_MESSAGES) { writer ->
                        var lastTs = 0L
                        var lastId = ""
                        while (true) {
                            val batch = agentMessageDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                            if (batch.isEmpty()) break
                            batch.forEach {
                                val dto = it.toDto()
                                writer.writeLine(json.encodeToString(AgentMessageDto.serializer(), if (plaintextExport) BackupSecurity.redactMessageForPlaintext(dto) else dto))
                            }
                            lastTs = batch.last().timestamp
                            lastId = batch.last().id
                        }
                    }
                    onProgress(65)
                    writeJsonlFileEntry(tar, FILE_TODOS) { writer ->
                        var lastTs = 0L
                        var lastId = ""
                        while (true) {
                            val batch = todoItemDao.getPageAfter(lastTs, lastId, PAGE_SIZE)
                            if (batch.isEmpty()) break
                            batch.forEach {
                                val dto = it.toDto()
                                writer.writeLine(json.encodeToString(TodoItemDto.serializer(), if (plaintextExport) BackupSecurity.redactTodoForPlaintext(dto) else dto))
                            }
                            lastTs = batch.last().createdAt
                            lastId = batch.last().id
                        }
                    }
                    onProgress(75)
                } else {
                    onProgress(75)
                }
                writePluginArchiveSections(tar, pluginSections)
                onProgress(95)
            }
        }
    }
}

internal fun BackupManagerImpl.workspaceSecretsPresent(): Boolean {
    var found = false
    backupLocalWorkspaces().forEach { ws ->
        if (found) return@forEach
        val root = File(ws.path)
        walkWorkspaceFiles(ws) { file, parts ->
            if (found) return@walkWorkspaceFiles
            val name = parts.lastOrNull()?.lowercase().orEmpty()
            val sensitiveName = (name == ".env" || name.startsWith(".env.") && !name.endsWith(".example") && !name.endsWith(".sample")) ||
                name.endsWith(".pem") || name.endsWith(".key") || name == "id_rsa" || name == "id_ed25519" ||
                name.contains("credentials") && (name.endsWith(".json") || name.endsWith(".xml"))
            if (sensitiveName) { found = true; return@walkWorkspaceFiles }
            if (file.length() in 1..(1024L * 1024)) {
                val bytes = com.hulicode.core.security.SecureFileIo.readBytesNoFollow(root, file, 1024L * 1024)
                if (bytes != null && bytes.none { it == 0.toByte() }) {
                    val text = bytes.toString(Charsets.UTF_8)
                    if (com.hulicode.core.util.LogRedactor.redactInlineSecrets(text) != text) found = true
                }
            }
        }
    }
    return found
}

internal suspend fun BackupManagerImpl.buildMetadata(options: BackupOptions): BackupMetadata {
    val includeSecrets = options.includeSecrets
    val providers = if (options.providers || options.modelParameters) aiProviderDao.getAllProvidersOnce() else emptyList()
    if (providers.size > BackupSecurity.MAX_METADATA_ITEMS) throw IllegalStateException("备份条目超过上限 ${BackupSecurity.MAX_METADATA_ITEMS}，已取消导出以免静默截断")
    val fontSettings = if (options.appSettings) fontSettingsRepository.snapshot() else null
    // 配置文件三目录共享同一导入上限（文件数/总字节）：逐目录各自计数会导出
    // 自己导入时被限量拒绝的备份（上下限不一致）。
    val configBudget = ConfigCollectBudget()
    val skillFiles = if (options.skills) collectSkillFiles(configBudget) else emptyList()
    val promptFiles = if (options.prompts) collectPromptFiles(configBudget) else emptyList()
    val agentFiles = if (options.prompts) collectAgentDefinitionFiles(configBudget) else emptyList()
    val memoryFiles = if (options.memory) collectMemoryFiles(configBudget) else emptyList()
    if (configBudget.skipped > 0) throw IllegalStateException("配置文件超过备份上限（跳过 ${configBudget.skipped} 个），已取消导出以免静默截断")
    return BackupMetadata(
        schemaVersion = currentSchemaVersion(),
        appVersion = appVersionName(),
        createdAt = System.currentTimeMillis(),
        // 各列表截断到导入上限：导出自己导不回来的备份比少带尾部条目更糟。
        providers = if (options.providers) providers.take(BackupSecurity.MAX_METADATA_ITEMS).map { it.toDto(includeSecrets) } else emptyList(),
        remoteConnections = if (options.remoteConnections) {
            remoteConnectionDao.getAllConnectionsOnce()
                .take(BackupSecurity.MAX_METADATA_ITEMS).map { it.toDto(includeSecrets) }
        } else emptyList(),
        remoteMounts = if (options.remoteConnections) {
            remoteConnectionDao.getAllMountsOnce()
                .take(BackupSecurity.MAX_METADATA_ITEMS).map { it.toDto() }
        } else emptyList(),
        mcpServers = if (options.mcpServers) {
            val servers = mcpConfigRepository.getGlobalServers()
                .take(BackupSecurity.MAX_METADATA_ITEMS)
            // 未勾「包含密钥」时剥离 MCP 密钥（env/headers/args/url），明文备份不带令牌。
            if (includeSecrets) servers else BackupSecurity.stripMcpSecrets(servers)
        } else emptyList(),
        globalPermissionRules = if (options.permissionRules) {
            permissionRulesRepository.getGlobalRulesOnce().take(BackupSecurity.MAX_METADATA_ITEMS)
        } else emptyList(),
        themeMode = if (options.appSettings) themeSettingsRepository.snapshot() else null,
        themePresetId = if (options.appSettings) themeSettingsRepository.presetSnapshot() else null,
        dynamicColorEnabled = if (options.appSettings) themeSettingsRepository.dynamicColorSnapshot() else false,
        fontMode = fontSettings?.mode?.name,
        fontScale = fontSettings?.fontScale ?: 1f,
        fontLineHeightScale = fontSettings?.lineHeightScale ?: 1f,
        keepaliveEnabled = if (options.appSettings) keepaliveSettingsRepository.snapshot() else false,
        liveNotificationEnabled = if (options.appSettings) liveNotificationSettingsRepository.snapshot() else false,
        approvalNotificationEnabled = if (options.appSettings) approvalNotificationSettingsRepository.snapshot() else false,
        screenOnEnabled = if (options.appSettings) screenOnSettingsRepository.snapshot() else false,
        agentSoundEnabled = if (options.appSettings) agentSoundSettingsRepository.snapshot() else false,
        autoRemoveStaleModels = if (options.appSettings) generalSettingsRepository.autoRemoveStaleModelsSnapshot() else true,
        startupSessionMode = if (options.appSettings) generalSettingsRepository.startupSessionModeSnapshot() else null,
        defaultSessionMode = if (options.appSettings) generalSettingsRepository.defaultSessionModeSnapshot() else null,
        firstByteTimeoutSec = if (options.appSettings) generalSettingsRepository.firstByteTimeoutSecSnapshot() else 300,
        streamIdleTimeoutSec = if (options.appSettings) generalSettingsRepository.streamIdleTimeoutSecSnapshot() else 300,
        maxNetworkRetries = if (options.appSettings) generalSettingsRepository.maxNetworkRetriesSnapshot() else 6,
        retryBaseDelaySec = if (options.appSettings) generalSettingsRepository.retryBaseDelaySecSnapshot() else 1,
        retryMaxDelaySec = if (options.appSettings) generalSettingsRepository.retryMaxDelaySecSnapshot() else 10,
        enterToSend = if (options.appSettings) generalSettingsRepository.enterToSendSnapshot() else false,
        compactionThresholdPercent = if (options.appSettings) generalSettingsRepository.compactionThresholdPercentSnapshot() else 90,
        sendFileMaxSizeMb = if (options.appSettings) generalSettingsRepository.sendFileMaxSizeMbSnapshot() else 100,
        deleteExternalWorkspaceSessions = if (options.appSettings) generalSettingsRepository.deleteExternalWorkspaceSessionsSnapshot() else false,
        logLevel = if (options.appSettings) logSettingsRepository.snapshot() else null,
        visionProviderId = if (options.appSettings) visionModelSettingsRepository.getVisionProviderId() else "",
        visionModel = if (options.appSettings) visionModelSettingsRepository.getVisionModel() else "",
        compactionProviderId = if (options.appSettings) compactionModelSettingsRepository.getCompactionProviderId() else "",
        compactionModel = if (options.appSettings) compactionModelSettingsRepository.getCompactionModel() else "",
        syncSettings = if (options.appSettings) syncSettingsRepository.snapshot() else null,
        workspaces = if (options.workspaceFiles) {
            collectWorkspaceMetas().take(BackupSecurity.MAX_METADATA_ITEMS)
        } else emptyList(),
        includesAppSettings = options.appSettings,
        gitCredentials = if (options.includeCredentials) {
            credentialRepository.getAll().first()
                .take(BackupSecurity.MAX_METADATA_ITEMS).map { it.toDto() }
        } else emptyList(),
        genericCredentials = if (options.includeCredentials) {
            genericCredentialRepository.getAll().first()
                .take(BackupSecurity.MAX_METADATA_ITEMS).map { it.toDto() }
        } else emptyList(),
        includesCredentials = options.includeCredentials,
        formatVersion = BACKUP_FORMAT_VERSION,
        includesSecrets = includeSecrets,
        strippedSecrets = !includeSecrets,
        modelParameters = if (options.modelParameters) collectModelParameters(providers) else emptyList(),
        skills = skillFiles,
        promptFiles = promptFiles,
        plugins = if (options.plugins) {
            collectPluginConfigs(includeSecrets).take(BackupSecurity.MAX_METADATA_ITEMS)
        } else emptyList(),
        defaultProviderId = if (options.appSettings) defaultModelSettingsRepository.getDefaultProviderId() else "",
        defaultModel = if (options.appSettings) defaultModelSettingsRepository.getDefaultModel() else "",
        titleProviderId = if (options.appSettings) titleModelSettingsRepository.getTitleProviderId() else "",
        titleModel = if (options.appSettings) titleModelSettingsRepository.getTitleModel() else "",
        imageGenProviderId = if (options.appSettings) imageGenModelSettingsRepository.getImageGenProviderId() else "",
        imageGenModel = if (options.appSettings) imageGenModelSettingsRepository.getImageGenModel() else "",
        modelReasoningEfforts = if (options.modelParameters) collectModelReasoningEfforts(providers) else emptyList(),
        subagentTiers = if (options.modelParameters) collectSubagentTiers() else emptyList(),
        languageTag = if (options.appSettings) languageSettingsRepository.snapshot() else null,
        disableSafetyInterception = if (options.appSettings) toolSafetySettingsRepository.disableSafetyInterceptionFlow.first() else false,
        backgroundAlpha = if (options.appSettings) backgroundSettingsRepository.alphaFlow.first() else null,
        pushNotification = if (options.appSettings) pushNotificationSettingsRepository.snapshot().let { cfg ->
            PushNotificationConfigDto(
                enabled = cfg.enabled,
                notifyOnComplete = cfg.notifyOnComplete,
                notifyOnFailure = cfg.notifyOnFailure,
                notifyOnApproval = cfg.notifyOnApproval,
                webhookEnabled = cfg.webhookEnabled,
                webhookType = cfg.webhookType.name,
                webhookUrl = if (includeSecrets) cfg.webhookUrl else "",
                emailEnabled = cfg.emailEnabled,
                smtpHost = cfg.smtpHost,
                smtpPort = cfg.smtpPort,
                smtpUsername = cfg.smtpUsername,
                smtpPassword = if (includeSecrets) cfg.smtpPassword else null,
                smtpFrom = cfg.smtpFrom,
                smtpTo = cfg.smtpTo,
                smtpSecurity = cfg.smtpSecurity.name
            )
        } else null,
        pushNotificationSecrets = options.appSettings && includeSecrets,
        updateAutoCheckEnabled = if (options.appSettings) updateCheckSettingsRepository.autoCheckEnabled else true,
        updateChannel = if (options.appSettings) updateCheckSettingsRepository.channel.name else "STABLE",
        sftpChannelLimit = if (options.appSettings) generalSettingsRepository.sftpChannelLimitFlow.first() else 3,
        sandboxKeepaliveEnabled = if (options.appSettings) generalSettingsRepository.sandboxKeepaliveEnabledFlow.first() else true,
        remoteSystemStatsEnabled = if (options.appSettings) generalSettingsRepository.remoteSystemStatsEnabledFlow.first() else true,
        executionMode = if (options.appSettings) executionModeStore.executionModeFlow.first().name else null,
        activeBackendId = if (options.appSettings) executionModeStore.activeBackendIdFlow.first() else null,
        // 未勾「包含密钥」时剥离容器 profile 的 env 值，明文备份不带注入的令牌。
        containerConfig = if (options.appSettings) {
            val config = collectContainerConfig()
            if (includeSecrets) config else BackupSecurity.stripContainerSecrets(config)
        } else null,
        proxyConfig = if (options.appSettings) collectProxyConfig(includeSecrets) else null,
        disabledSkills = if (options.skills) {
            skillConfigRepository.disabledNames().take(BackupSecurity.MAX_METADATA_ITEMS)
        } else emptyList(),
        agentDefinitions = agentFiles,
        memoryFiles = memoryFiles,
        includesWorkspaceFiles = options.workspaceFiles,
        includesMcpServers = options.mcpServers,
        includesPermissionRules = options.permissionRules,
        includesRemoteConnections = options.remoteConnections,
        includesProviders = options.providers,
        includesPlugins = options.plugins
    )
}

/** 收集每个模型的全量参数：以提供商的 models 列表为准，合并自定义元数据缓存。 */
internal suspend fun BackupManagerImpl.collectModelParameters(providers: List<AIProviderEntity>): List<ModelParameterDto> {
    val custom = customModelMetadataStore.all()
    val result = mutableListOf<ModelParameterDto>()
    providers.forEach { provider ->
        (if (provider.models.trimStart().startsWith("[")) runCatching { json.decodeFromString<List<String>>(provider.models) }.getOrDefault(emptyList()) else provider.models.split("\n")).filter { it.isNotBlank() }.forEach { model ->
            val key = modelMetadataKey(provider.id, model)
            val metadata = custom[key]
            result += (metadata ?: ModelMetadata(
                id = model,
                providerId = provider.id,
                displayName = model,
                contextTokens = 0
            )).toParameterDto(key)
        }
    }
    return result.take(BackupSecurity.MAX_METADATA_ITEMS)
}

/** 收集模型级思考强度记忆（仅导出存在记忆的条目）。 */
internal suspend fun BackupManagerImpl.collectModelReasoningEfforts(
    providers: List<AIProviderEntity>
): List<com.hulicode.feature.backup.domain.ModelReasoningEffortDto> {
    val result = mutableListOf<com.hulicode.feature.backup.domain.ModelReasoningEffortDto>()
    providers.forEach { provider ->
        (if (provider.models.trimStart().startsWith("[")) runCatching { json.decodeFromString<List<String>>(provider.models) }.getOrDefault(emptyList()) else provider.models.split("\n")).filter { it.isNotBlank() }.forEach { model ->
            val effort = modelReasoningEffortRepository.get(provider.id, model)
            if (effort != null) {
                result += com.hulicode.feature.backup.domain.ModelReasoningEffortDto(
                    key = "${provider.id}:$model",
                    effort = effort
                )
            }
        }
    }
    return result.take(BackupSecurity.MAX_METADATA_ITEMS)
}

/** 子代理模型档位（light/standard/strong）。 */
internal suspend fun BackupManagerImpl.collectSubagentTiers(): List<com.hulicode.feature.backup.domain.SubagentTierDto> =
    subagentTierSettingsRepository.snapshot().map { (tier, selection) ->
        com.hulicode.feature.backup.domain.SubagentTierDto(tier.apiValue, selection.providerId, selection.model)
    }

/** 配置文件收集预算：技能/提示词/子代理三目录共享导入侧的文件数与总字节上限。 */
internal class ConfigCollectBudget {
    var files: Int = 0
    var bytes: Long = 0
    var skipped: Int = 0

    /** 尝试计入一个文件；超限返回 false（调用方跳过该文件）。 */
    fun tryAdd(byteCount: Int): Boolean {
        if (files >= BackupSecurity.MAX_CONFIG_FILES) { skipped++; return false }
        if (bytes + byteCount > BackupSecurity.MAX_CONFIG_TOTAL_BYTES) { skipped++; return false }
        files++
        bytes += byteCount
        return true
    }
}

/** 全局技能目录里的文件（含 skills.json），路径为相对技能根的容器路径。 */
internal suspend fun BackupManagerImpl.collectSkillFiles(
    budget: ConfigCollectBudget = ConfigCollectBudget()
): List<SkillFileDto> =
    collectDirFiles(com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, SKILLS_DIR).absolutePath, budget)
        .map { (rel, content) -> SkillFileDto(path = "$SKILLS_DIR/$rel", content = content) }

/** 提示词自定义覆盖目录里的文件。 */
internal suspend fun BackupManagerImpl.collectPromptFiles(
    budget: ConfigCollectBudget = ConfigCollectBudget()
): List<PromptFileDto> =
    collectDirFiles(com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, PROMPTS_CUSTOM_DIR).absolutePath, budget)
        .map { PromptFileDto(path = it.first, content = it.second) }

/** 子代理（agents 目录）文件。 */
internal suspend fun BackupManagerImpl.collectAgentDefinitionFiles(
    budget: ConfigCollectBudget = ConfigCollectBudget()
): List<SkillFileDto> =
    collectDirFiles(com.hulicode.core.security.HostPrivateDir.privateDir(containerInstaller.hulicodeDir, AGENTS_DIR).absolutePath, budget)
        .map { SkillFileDto(path = "$AGENTS_DIR/$it.first", content = it.second) }

/**
 * 记忆文件：全局 `memory/ *.md` + 私有项目 `memory/projects/<库>/ *.md`。
 * 本地项目记忆在工作区 `.hulicode/memory/` 内，随工作区文件备份（勾选时）；
 * 这里只带 App 私有目录下的两类，避免与工作区段重复。符号链接不跟随，
 * 非 .md 文件与更深层嵌套不带（与记忆库口径一致）。
 */
internal suspend fun BackupManagerImpl.collectMemoryFiles(
    budget: ConfigCollectBudget = ConfigCollectBudget()
): List<com.hulicode.feature.backup.domain.NamedFileDto> {
    val memoryRoot = com.hulicode.core.security.HostPrivateDir.migrateDir(containerInstaller.hulicodeDir, MEMORY_DIR)
    if (java.nio.file.Files.isSymbolicLink(memoryRoot.toPath()) ||
        !memoryRoot.isDirectory
    ) {
        return emptyList()
    }
    val candidates = mutableListOf<Pair<String, File>>()
    memoryRoot.listFiles()?.forEach { file ->
        if (file.isFile && file.extension.equals("md", ignoreCase = true)) {
            candidates += file.name to file
        }
    }
    val projectsDir = File(memoryRoot, "projects")
    if (!java.nio.file.Files.isSymbolicLink(projectsDir.toPath()) &&
        projectsDir.isDirectory
    ) {
        projectsDir.listFiles()?.forEach { store ->
            if (store.isDirectory &&
                !java.nio.file.Files.isSymbolicLink(store.toPath())
            ) {
                store.listFiles()?.forEach { file ->
                    if (file.isFile && file.extension.equals("md", ignoreCase = true)) {
                        candidates += "projects/${store.name}/${file.name}" to file
                    }
                }
            }
        }
    }
    val result = mutableListOf<com.hulicode.feature.backup.domain.NamedFileDto>()
    for ((rel, file) in candidates.sortedBy { it.first }) {
        val bytes = com.hulicode.core.security.SecureFileIo.readBytesNoFollow(
            memoryRoot, file,
            com.hulicode.feature.backup.domain.BackupSecurity.MAX_MEMORY_FILE_BYTES.toLong()
        ) ?: continue
        if (!budget.tryAdd(bytes.size)) continue
        result += com.hulicode.feature.backup.domain.NamedFileDto(
            path = rel, content = bytes.toString(Charsets.UTF_8)
        )
    }
    return result
}

/** 插件安装记录（不含插件包本身）。 */
internal suspend fun BackupManagerImpl.collectPluginConfigs(
    includeSecrets: Boolean = false
): List<PluginConfigDto> {
    pluginManager.ensureLoaded()
    return pluginManager.plugins.value.map { plugin ->
        PluginConfigDto(
            id = plugin.record.id,
            version = plugin.record.version,
            enabled = plugin.record.enabled,
            installedAt = plugin.record.installedAt,
            origin = plugin.record.origin,
            archiveSha256 = plugin.record.archiveSha256,
            manifestSha256 = plugin.record.manifestSha256,
            sourceId = plugin.record.sourceId,
            sourceName = plugin.record.sourceName,
            // 来源 URL 可能带 userinfo/查询令牌：未含密钥时剥离。
            indexUrl = plugin.record.indexUrl?.let {
                if (includeSecrets) it else BackupSecurity.stripUrlSecrets(it)
            },
            repository = plugin.record.repository?.let {
                if (includeSecrets) it else BackupSecurity.stripUrlSecrets(it)
            },
            official = plugin.record.official,
            dependenciesReady = plugin.record.dependenciesReady,
            dependenciesHash = plugin.record.dependenciesHash,
            dependencyFingerprint = plugin.record.dependencyFingerprint,
            sourceKind = plugin.record.sourceKind,
            devDirName = plugin.record.devDirName,
            installRevision = plugin.record.installRevision,
            hasThemes = plugin.record.hasThemes
        )
    }
}

/** 容器配置（含 InstaBox 远程工作区的容器 profile）；条目截断到导入上限。 */
internal suspend fun BackupManagerImpl.collectContainerConfig(): ContainerConfigDto =
    ContainerConfigDto(
        activeProfileId = containerSettings.activeProfileIdFlow.first(),
        defaultContainerId = containerSettings.defaultContainerIdFlow.first(),
        customProfiles = containerSettings.customProfilesFlow.first()
            .take(BackupSecurity.MAX_METADATA_ITEMS)
            .map { profile ->
                profile.copy(
                    env = profile.env.entries.take(256).associate { it.key to it.value },
                    extraArgs = profile.extraArgs.take(256),
                    extraBindings = profile.extraBindings.take(256)
                )
            }
    )

/** 全局代理配置；未勾选「包含密钥」时密码留空。 */
internal fun BackupManagerImpl.collectProxyConfig(includeSecrets: Boolean): ProxyConfigDto {
    val cfg = proxySettingsRepository.config.value
    return ProxyConfigDto(
        enabled = cfg.enabled,
        type = cfg.type.name,
        host = cfg.host,
        port = cfg.port,
        username = cfg.username,
        password = if (includeSecrets) cfg.password else null,
        noProxy = cfg.noProxy
    )
}

/**
 * 读取目录下所有文本文件（相对路径 + 内容），失败返回空列表。
 * 符号链接一律跳过（文件与目录都不跟随）：skills/prompts 目录在容器绑定区，
 * 容器可预埋指向宿主私有凭证目录的链接，若跟随读取会把私有凭证带进备份
 * （含明文自动备份）。同时限文件数/单文件/总量，与导入侧上限对齐。
 */
private suspend fun BackupManagerImpl.collectDirFiles(
    dir: String,
    budget: ConfigCollectBudget
): List<Pair<String, String>> {
    val absolute = File(dir)
    if (java.nio.file.Files.isSymbolicLink(absolute.toPath()) || !absolute.isDirectory) return emptyList()
    val result = mutableListOf<Pair<String, String>>()
    absolute.walkTopDown()
        .onEnter { d -> !java.nio.file.Files.isSymbolicLink(d.toPath()) }
        .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
        .forEach { file ->
            // 检查与读取必须原子：walk 后容器进程可把文件/父目录换成指向
            // credentials-private 的符号链接，普通 readText 会把令牌带进
            // 明文/自动备份。dirfd O_NOFOLLOW 打开，任一组件是链接即跳过。
            val bytes = com.hulicode.core.security.SecureFileIo.readBytesNoFollow(
                absolute, file, BackupSecurity.MAX_CONFIG_FILE_BYTES.toLong()
            ) ?: return@forEach
            if (bytes.any { it == 0.toByte() }) { budget.skipped++; return@forEach }
            val content = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            }.getOrElse { budget.skipped++; return@forEach }
            if (!budget.tryAdd(content.toByteArray(Charsets.UTF_8).size)) return@forEach
            result += file.relativeTo(absolute).invariantSeparatorsPath to content
        }
    return result
}

internal fun BackupManagerImpl.writeMetadataEntry(tar: TarArchiveOutputStream, metadata: BackupMetadata) {
    val content = json.encodeToString(BackupMetadata.serializer(), metadata).toByteArray(Charsets.UTF_8)
    writeTarEntry(tar, FILE_METADATA, content)
}

/**
 * 先将 jsonl 写入一个临时文件，获取确切的 [File.length] 设置 TarArchiveEntry.size，
 * 然后流式拷入 TarArchiveOutputStream，避免在 Header 中 size 设为 0 导致写入越界异常。
 */
internal suspend fun BackupManagerImpl.writeJsonlFileEntry(
    tar: TarArchiveOutputStream,
    entryName: String,
    block: suspend (JsonlWriter) -> Unit
) {
    val tmp = createTempFile()
    try {
        FileOutputStream(tmp).use { fos ->
            val writer = JsonlWriter(fos)
            block(writer)
            writer.flush()
        }
        val entry = TarArchiveEntry(entryName).apply { size = tmp.length() }
        tar.putArchiveEntry(entry)
        FileInputStream(tmp).use { fis -> fis.copyTo(tar) }
        tar.closeArchiveEntry()
    } finally {
        tmp.delete()
    }
}

// ── 工作区文件备份 ──────────────────────────────────────────

/** 仅备份内部本地工作区；外部本地工作区是用户设备上的目录，不属于 App 私有数据，不纳入备份。 */
internal fun BackupManagerImpl.backupLocalWorkspaces(): List<Workspace> =
    workspaceRepository.workspaces.value.filter { it.type != WorkspaceType.EXTERNAL_LOCAL }

/** 第一遍：统计每个本地工作区将备份的文件数（写 metadata 用）。 */
internal fun BackupManagerImpl.collectWorkspaceMetas(): List<WorkspaceBackupMeta> =
    backupLocalWorkspaces().mapNotNull { ws ->
        var count = 0
        walkWorkspaceFiles(ws) { _, _ -> count++ }
        if (count > 0) WorkspaceBackupMeta(ws.name, count) else null
    }

/** 第二遍：把各本地工作区文件写入 tar（`workspaces/<name>/<相对路径>`）。 */
internal fun BackupManagerImpl.writeWorkspaceEntries(
    tar: TarArchiveOutputStream,
    totalFiles: Int = 0,
    onProgress: (Int) -> Unit = {}
) {
    var done = 0
    backupLocalWorkspaces().forEach { ws ->
        val root = File(ws.path)
        if (root.isDirectory && !java.nio.file.Files.isSymbolicLink(root.toPath())) {
            root.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .filter { it.isDirectory && it != root && (it.listFiles()?.isEmpty() == true) }
                .forEach { dir ->
                    val rel = dir.relativeTo(root).invariantSeparatorsPath
                    if (!rel.startsWith(".git/") && rel != ".git") {
                        tar.putArchiveEntry(TarArchiveEntry("workspaces/${ws.name}/$rel/"))
                        tar.closeArchiveEntry()
                    }
                }
        }
        walkWorkspaceFiles(ws) { file, parts ->
            val entryName = "workspaces/${ws.name}/${parts.joinToString("/")}"
            if (BackupSecurity.isGitConfigPath(parts)) {
                // .git/config 可能带远程 URL 令牌与 hooksPath 等可执行配置：
                // 净化后写入，明文/自动备份不带 token，还原不带可执行键。
                val bytes = com.hulicode.core.security.SecureFileIo.readBytesNoFollow(
                    root, file, 1024L * 1024
                )
                if (bytes != null) {
                    val sanitized = BackupSecurity.sanitizeGitConfig(bytes.toString(Charsets.UTF_8))
                    writeTarEntry(tar, entryName, sanitized.toByteArray(Charsets.UTF_8))
                }
            } else {
                writeTarFileEntry(tar, entryName, root, file)
            }
            done++
            if (totalFiles > 0) onProgress(5 + (done * 30 / totalFiles))
        }
    }
    onProgress(35)
}

/**
 * 递归遍历本地工作区，按「.gitignore（锚定）+ 同步忽略清单」排除文件；
 * `.git` 目录强制包含（其内部不参与忽略判断），但 `.git/hooks`、
 * `.git` gitdir 指针与 `.git-credentials`/`.netrc` 凭据文件永不备份，
 * `.git/config` 写入时净化（见 [writeWorkspaceEntries]）；符号链接跳过。
 */
internal fun BackupManagerImpl.walkWorkspaceFiles(
    workspace: Workspace,
    onFile: (File, List<String>) -> Unit
) {
    val root = File(workspace.path)
    if (java.nio.file.Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return
    val customIgnores = syncSettingsRepository.ignoredPatterns.value
        .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    val gitignorePatterns = parseGitIgnore(root, File(root, ".gitignore"))

    fun walk(dir: File, relParts: List<String>) {
        dir.listFiles()?.forEach { f ->
            val parts = relParts + f.name
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) return@forEach
            // hooks 可执行、gitdir 指针可指向工作区外、凭据文件含明文令牌：
            // 即使在强制包含的 .git 内也一律排除。
            if (BackupSecurity.isGitHooksPath(parts) ||
                (f.isFile && BackupSecurity.isGitDirPointerPath(parts)) ||
                f.name == ".git-credentials" || f.name == ".netrc"
            ) return@forEach
            if (parts.first() != ".git" &&
                (customIgnores.any { it in parts } ||
                    GitIgnoreMatcher.isIgnored(gitignorePatterns, parts, anchored = true))
            ) {
                return@forEach
            }
            if (f.isDirectory) walk(f, parts) else onFile(f, parts)
        }
    }
    walk(root, emptyList())
}

/** 解析工作区根 .gitignore：去空行/注释/结尾斜杠。 */
internal fun BackupManagerImpl.parseGitIgnore(root: File, file: File): List<String> {
    val bytes = com.hulicode.core.security.SecureFileIo.readBytesNoFollow(
        root, file, 1024L * 1024
    ) ?: return emptyList()
    return bytes.toString(Charsets.UTF_8).lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.trim().removeSuffix("/") }
}

/**
 * 把工作区文件写入 tar：dirfd O_NOFOLLOW 打开（检查与读取原子化），
 * 大小取打开时刻 fstat 且只写该字节数。walk 与打开之间文件被换成
 * 指向 credentials-private 的符号链接时打开失败、跳过该文件，
 * 绝不把令牌带进明文/自动备份。
 */
internal fun BackupManagerImpl.writeTarFileEntry(
    tar: TarArchiveOutputStream,
    name: String,
    root: File,
    file: File
) {
    val opened = com.hulicode.core.security.SecureFileIo.openNoFollow(root, file) ?: return
    opened.use { input ->
        val entry = TarArchiveEntry(name).apply { size = opened.size; if (file.canExecute()) mode = 0b111101101 }
        tar.putArchiveEntry(entry)
        val buffer = ByteArray(64 * 1024)
        var remaining = opened.size
        while (remaining > 0) {
            val n = input.stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (n < 0) {
                throw java.io.IOException("文件在备份期间被截断：$name")
            } else {
                tar.write(buffer, 0, n)
                remaining -= n
            }
        }
        tar.closeArchiveEntry()
    }
}

/** 带内部缓冲的 jsonl 写入器：行缓冲满 64KB 时刷入 tar 流，避免逐行写系统调用。 */
internal class JsonlWriter(private val out: OutputStream) {
    private val buffer = ByteArrayOutputStream(64 * 1024)

    fun writeLine(line: String) {
        buffer.write(line.toByteArray(Charsets.UTF_8))
        buffer.write('\n'.code)
        if (buffer.size() >= 64 * 1024) flush()
    }

    fun flush() {
        buffer.writeTo(out)
        buffer.reset()
    }
}
