package com.hulicode.feature.backup.data

import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.agent.data.local.entity.TodoItemEntity
import com.hulicode.feature.backup.domain.AgentMessageDto
import com.hulicode.feature.backup.domain.ChatSessionDto
import com.hulicode.feature.backup.domain.ModelParameterDto
import com.hulicode.feature.backup.domain.GenericCredentialDto
import com.hulicode.feature.backup.domain.GitCredentialDto
import com.hulicode.feature.backup.domain.ProviderDto
import com.hulicode.feature.backup.domain.RemoteConnectionDto
import com.hulicode.feature.backup.domain.RemoteMountDto
import com.hulicode.feature.backup.domain.RestoreStats
import com.hulicode.feature.backup.domain.TodoItemDto
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
import com.hulicode.feature.settings.domain.service.isHuliGatewayProviderIdentity
import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.hulicode.feature.workspace.data.local.entity.RemoteMountEntity
import com.hulicode.feature.workspace.domain.model.RemoteProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// ── Git 凭据 ↔ DTO ──────────────────────────────────────

internal fun com.hulicode.feature.credentials.domain.model.GitCredential.toDto() = GitCredentialDto(
    id = id,
    host = host,
    username = username,
    token = token,
    platformId = platformId,
    port = port,
    email = email,
    authType = authType.name,
    sshPrivateKey = sshPrivateKey,
    sshPublicKey = sshPublicKey,
    oauthRefreshToken = oauthRefreshToken,
    oauthExpiresAt = oauthExpiresAt,
    oauthClientId = oauthClientId
)

internal fun GitCredentialDto.toDomain() = com.hulicode.feature.credentials.domain.model.GitCredential(
    id = id,
    host = host,
    username = username,
    token = token,
    platformId = platformId,
    port = port,
    email = email,
    authType = runCatching {
        com.hulicode.feature.credentials.domain.model.GitCredentialAuthType.valueOf(authType)
    }.getOrDefault(com.hulicode.feature.credentials.domain.model.GitCredentialAuthType.TOKEN),
    sshPrivateKey = sshPrivateKey,
    sshPublicKey = sshPublicKey,
    oauthRefreshToken = oauthRefreshToken,
    oauthExpiresAt = oauthExpiresAt,
    oauthClientId = oauthClientId
)

// ── 通用凭证 ↔ DTO ──────────────────────────────────────

internal fun com.hulicode.feature.credentials.domain.model.GenericCredential.toDto() = GenericCredentialDto(
    id = id,
    name = name,
    server = server,
    username = username,
    secret = secret,
    note = note,
    type = type.name,
    createdAt = createdAt
)

internal fun GenericCredentialDto.toDomain() = com.hulicode.feature.credentials.domain.model.GenericCredential(
    id = id,
    name = name,
    server = server,
    username = username,
    secret = secret,
    note = note,
    type = com.hulicode.feature.credentials.domain.model.GenericCredentialType.fromName(type),
    createdAt = createdAt
)

// ── Entity ↔ DTO 转换 ──────────────────────────────────────

internal fun AIProviderEntity.toDto(includeSecrets: Boolean = false): ProviderDto {
    // 公益站账号令牌不进备份：即使勾选包含密钥也剥离，导入后需重新登录。
    val gatewayAccount = isHuliGatewayProviderIdentity(id, baseUrl)
    val withSecrets = includeSecrets && !gatewayAccount
    return ProviderDto(
    id = id,
    name = name,
    type = type,
    apiKey = if (withSecrets) KeystoreCipher.decryptStringStrict(apiKey) else "",
    // 未含密钥时 baseUrl 的 userinfo/查询/片段令牌一并剥离，明文/自动备份不带令牌。
    baseUrl = if (withSecrets) baseUrl else BackupSecurity.stripUrlSecrets(baseUrl),
    defaultModel = defaultModel,
    models = models,
    selectedModel = selectedModel,
    isEnabled = isEnabled,
    useFullUrl = useFullUrl,
    useResponseApi = useResponseApi,
    useResponseWebSocket = useResponseWebSocket,
    anthropicCacheBreakpoints = anthropicCacheBreakpoints,
    openaiChatCacheKey = openaiChatCacheKey,
    dashboardScriptPath = dashboardScriptPath,
    dashboardRefreshInterval = dashboardRefreshInterval,
    sortOrder = sortOrder,
    multiKeyEnabled = multiKeyEnabled,
    apiKeys = if (withSecrets) KeystoreCipher.decryptStringStrict(apiKeys) else "",
    keyRotationStrategy = keyRotationStrategy,
    keyFailoverThreshold = keyFailoverThreshold,
    keyCooldownMinutes = keyCooldownMinutes,
    scriptParams = if (withSecrets) KeystoreCipher.decryptStringStrict(scriptParams) else null,
    keySwitchStatusCodes = keySwitchStatusCodes,
    maxConcurrentRequests = maxConcurrentRequests,
    vendorProfileId = vendorProfileId,
    secretsStripped = !withSecrets
    )
}

/** 备份里的 ProviderDto → Entity；导入时若密钥段被剥离（apiKey 空且 secretsStripped=true），保留本地已有 key。 */
internal fun ProviderDto.toEntity(existing: AIProviderEntity? = null): AIProviderEntity {
    // 保留本地 Key 的前提：端点同源且类型不变。恶意备份只改 baseUrl（不带 Key）
    // 时若仍保留本地 Key，下一次请求就会把 Key 发到第三方——此时宁可清空 Key。
    // 公益站账号登录状态不随备份迁移：导入一律清空令牌（旧备份里即使带了也不恢复），需重新登录。
    val gatewayAccount = isHuliGatewayProviderIdentity(id, baseUrl)
    val sameEndpoint = !gatewayAccount && existing != null && existing.type == type &&
        BackupSecurity.sameOrigin(existing.baseUrl, baseUrl)
    val keepExistingKey = secretsStripped && apiKey.isBlank() && sameEndpoint
    val keepExistingKeys = secretsStripped && apiKeys.isNullOrBlank() && sameEndpoint
    val keepExistingScriptParams = secretsStripped && scriptParams == null && sameEndpoint &&
        (existing?.dashboardScriptPath.orEmpty() == dashboardScriptPath.orEmpty())
    return AIProviderEntity(
        id = id,
        name = name,
        type = type,
        apiKey = if (gatewayAccount) KeystoreCipher.encryptStringStrict("") else if (keepExistingKey) existing!!.apiKey else KeystoreCipher.encryptStringStrict(apiKey),
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        models = models,
        selectedModel = selectedModel,
        isEnabled = isEnabled,
        useFullUrl = useFullUrl,
        useResponseApi = useResponseApi,
        useResponseWebSocket = useResponseWebSocket ?: false,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints ?: true,
        openaiChatCacheKey = openaiChatCacheKey ?: false,
        dashboardScriptPath = dashboardScriptPath ?: "",
        dashboardRefreshInterval = dashboardRefreshInterval ?: 5,
        sortOrder = sortOrder ?: 0,
        multiKeyEnabled = multiKeyEnabled ?: false,
        apiKeys = if (gatewayAccount) KeystoreCipher.encryptStringStrict("") else if (keepExistingKeys) existing!!.apiKeys else KeystoreCipher.encryptStringStrict(apiKeys ?: ""),
        keyRotationStrategy = keyRotationStrategy ?: "SEQUENTIAL",
        keyFailoverThreshold = keyFailoverThreshold ?: 2,
        keyCooldownMinutes = keyCooldownMinutes ?: 5,
        scriptParams = if (keepExistingScriptParams) existing!!.scriptParams else KeystoreCipher.encryptStringStrict(scriptParams ?: ""),
        keySwitchStatusCodes = keySwitchStatusCodes ?: "",
        maxConcurrentRequests = (maxConcurrentRequests ?: DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS)
            .coerceAtLeast(0),
        vendorProfileId = vendorProfileId
    )
}

/** 模型元数据 → 备份 DTO；[key] 为「提供商ID:模型名」复合键。 */
internal fun ModelMetadata.toParameterDto(key: String) = ModelParameterDto(
    key = key,
    id = id,
    providerId = providerId,
    displayName = displayName,
    contextTokens = contextTokens,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    supportsTools = supportsTools,
    supportsVision = supportsVision,
    supportsReasoning = supportsReasoning,
    supportsCustomTemperature = supportsCustomTemperature,
    supportsImageOutput = supportsImageOutput,
    reasoningLevels = reasoningLevels,
    reasoningCanDisable = reasoningCanDisable,
    reasoningBudgetMin = reasoningBudgetMin,
    reasoningBudgetMax = reasoningBudgetMax,
    reasoningDefaultLevel = reasoningDefaultLevel,
    inputCostUsdPerM = inputCostUsdPerM,
    outputCostUsdPerM = outputCostUsdPerM,
    cacheReadCostUsdPerM = cacheReadCostUsdPerM,
    cacheWriteCostUsdPerM = cacheWriteCostUsdPerM,
    modelType = modelType.name,
    source = source.name
)

/** 备份 DTO → 模型元数据；“采样参数”当前应用无对应持久化字段，仅在 DTO 层保留。 */
internal fun ModelParameterDto.toModelMetadata(): ModelMetadata = ModelMetadata(
    id = id,
    providerId = providerId,
    displayName = displayName.ifBlank { id },
    contextTokens = contextTokens,
    inputTokens = inputTokens,
    outputTokens = outputTokens,
    supportsTools = supportsTools,
    supportsVision = supportsVision,
    supportsReasoning = supportsReasoning,
    supportsCustomTemperature = supportsCustomTemperature,
    supportsImageOutput = supportsImageOutput,
    reasoningLevels = reasoningLevels,
    reasoningCanDisable = reasoningCanDisable,
    reasoningBudgetMin = reasoningBudgetMin,
    reasoningBudgetMax = reasoningBudgetMax,
    reasoningDefaultLevel = reasoningDefaultLevel,
    inputCostUsdPerM = inputCostUsdPerM,
    outputCostUsdPerM = outputCostUsdPerM,
    cacheReadCostUsdPerM = cacheReadCostUsdPerM,
    cacheWriteCostUsdPerM = cacheWriteCostUsdPerM,
    modelType = runCatching { ModelMetadata.ModelType.valueOf(modelType) }.getOrDefault(ModelMetadata.ModelType.CHAT),
    source = runCatching { ModelMetadata.Source.valueOf(source) }.getOrDefault(ModelMetadata.Source.INFERRED)
)

internal fun RemoteConnectionEntity.toDto(includeSecrets: Boolean = false) = RemoteConnectionDto(
    id, name, protocol.name, host, port, username, authType,
    if (includeSecrets) KeystoreCipher.decryptStringStrict(authData) else "",
    if (includeSecrets) passphrase?.let { KeystoreCipher.decryptStringStrict(it) } else null,
    secretsStripped = !includeSecrets,
    sortOrder
)

/** 旧备份可能含已移除的协议（本地通道），此类记录跳过不恢复。 */
internal fun RemoteConnectionDto.toEntity(existing: RemoteConnectionEntity? = null): RemoteConnectionEntity? {
    val parsed = runCatching { RemoteProtocol.valueOf(protocol) }.getOrNull() ?: return null
    // 保留本地密码/口令的前提：协议+主机+端口+用户名全同；改 host 的备份不得带走本地密码。
    val sameTarget = existing != null && existing.protocol == parsed &&
        existing.host.equals(host, ignoreCase = true) && existing.port == port &&
        existing.username == username
    val keepAuth = secretsStripped && authData.isBlank() && sameTarget
    val keepPass = secretsStripped && passphrase.isNullOrBlank() && sameTarget
    return RemoteConnectionEntity(
        id, name, parsed, host, port, username, authType,
        if (keepAuth) existing!!.authData else if (authType.equals("PASSWORD", ignoreCase = true)) KeystoreCipher.encryptStringStrict(authData) else authData,
        if (keepPass) existing!!.passphrase else passphrase?.let { KeystoreCipher.encryptStringStrict(it) },
        sortOrder = sortOrder ?: 0
    )
}

internal fun RemoteMountEntity.toDto() = RemoteMountDto(id, connectionId, remotePath, localMountPath, isActive, autoConnect)
internal fun RemoteMountDto.toEntity() = RemoteMountEntity(id, connectionId, remotePath, localMountPath, isActive, autoConnect)

internal fun ChatSessionEntity.toDto() = ChatSessionDto(
    id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
    mode = mode, modeBeforePlan = modeBeforePlan, reasoningEffort = reasoningEffort, fastMode = fastMode, providerId = providerId,
    model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
    workflowId = workflowId, workflowState = workflowState,
    backendInstanceId = backendInstanceId, workspaceId = workspaceId,
    repoPath = repoPath, repoOwnerSessionId = repoOwnerSessionId
)

internal fun ChatSessionDto.toEntity() = ChatSessionEntity(
    id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
    mode = mode, modeBeforePlan = modeBeforePlan, reasoningEffort = reasoningEffort, fastMode = fastMode, providerId = providerId,
    model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
    workflowId = workflowId, workflowState = workflowState,
    backendInstanceId = backendInstanceId, workspaceId = workspaceId,
    repoPath = repoPath, repoOwnerSessionId = repoOwnerSessionId
)

internal fun AgentMessageEntity.toDto() = AgentMessageDto(
    id = id,
    sessionId = sessionId,
    role = role,
    content = content,
    timestamp = timestamp,
    toolCallsJson = toolCallsJson,
    toolCallId = toolCallId,
    toolName = toolName,
    toolArgs = toolArgs,
    isError = isError,
    reasoning = reasoning,
    signature = signature,
    attachmentsJson = attachmentsJson,
    isCompacted = isCompacted,
    isContextSummary = isContextSummary,
    isCompactionMarker = isCompactionMarker,
    thinkingBlocksJson = thinkingBlocksJson,
    isContextExcluded = isContextExcluded,
    compactedBySummaryId = compactedBySummaryId,
    ttfbMillis = ttfbMillis,
    generationWindowMillis = generationWindowMillis
)

internal fun AgentMessageDto.toEntity(): AgentMessageEntity {
    val summary = isContextSummary || (role == "ASSISTANT" && content.startsWith(
        com.hulicode.feature.agent.domain.model.CONTEXT_SUMMARY_LEGACY_PREFIX
    ))
    val excluded = isContextExcluded || (
        isCompacted && !summary && !isCompactionMarker && role == "ASSISTANT" &&
            toolCallsJson == null && compactedBySummaryId == null && isLegacyUsageTable(content)
    )
    return AgentMessageEntity(
        id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
        isError, reasoning, signature, attachmentsJson, isCompacted && !excluded, summary, isCompactionMarker,
        thinkingBlocksJson = thinkingBlocksJson,
        isContextExcluded = excluded,
        compactedBySummaryId = if (excluded) null else compactedBySummaryId,
        ttfbMillis = ttfbMillis,
        generationWindowMillis = generationWindowMillis
    )
}

private fun isLegacyUsageTable(content: String): Boolean {
    val lines = content.split('\n')
    if (lines.size != 7 || lines[0] != "| 项目 | 今日 | 累计 |" || lines[1] != "|---|---|---|") {
        return false
    }
    val labels = listOf("调用次数", "输入 tokens", "输出 tokens", "缓存命中 tokens", "预估费用")
    return labels.indices.all { index ->
        val line = lines[index + 2]
        line.startsWith("| ${labels[index]} | ") && line.endsWith(" |") &&
            line.count { it == '|' } == 4 && line.split('|').let { columns ->
                columns[2].startsWith(" ") && columns[2].endsWith(" ") &&
                    columns[3].startsWith(" ") && columns[3].endsWith(" ")
            }
    }
}

internal fun TodoItemEntity.toDto() = TodoItemDto(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)
internal fun TodoItemDto.toEntity() = TodoItemEntity(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)

internal fun RestoreStats.toJson(): JsonObject = buildJsonObject {
    put("providers", providers)
    put("remoteConnections", remoteConnections)
    put("remoteMounts", remoteMounts)
    put("chatSessions", chatSessions)
    put("agentMessages", agentMessages)
    put("todoItems", todoItems)
    put("mcpServers", mcpServers)
    put("globalPermissionRules", globalPermissionRules)
    put("workspaceFiles", workspaceFiles)
    put("modelParameters", modelParameters)
    put("skills", skills)
    put("promptFiles", promptFiles)
    put("plugins", plugins)
    put("appSettingsRestored", appSettingsRestored)
    put("credentials", credentials)
    put("gitCredentials", gitCredentials)
    put("genericCredentials", genericCredentials)
}
