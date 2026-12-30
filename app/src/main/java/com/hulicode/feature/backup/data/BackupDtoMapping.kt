package com.hulicode.feature.backup.data

import com.hulicode.core.security.KeystoreCipher
import com.hulicode.feature.backup.domain.BackupSecurity
import com.hulicode.feature.agent.data.local.entity.AgentMessageEntity
import com.hulicode.feature.agent.data.local.entity.ChatSessionEntity
import com.hulicode.feature.agent.domain.session.SessionRepoBindings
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
import com.hulicode.feature.agent.domain.provider.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_BASE_URL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_GATE_ID
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MODEL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_PROFILE_ID
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.freeConcurrencyLimit
import com.hulicode.feature.agent.domain.provider.model.hasAuthHeader
import com.hulicode.feature.agent.domain.provider.model.isFreeConcurrencyChannelFields
import com.hulicode.feature.agent.domain.provider.model.isLegacyHuliGatewayProvider
import com.hulicode.feature.agent.domain.provider.model.isFreeGatewayHost
import com.hulicode.feature.agent.domain.provider.model.providerKeyBaseUrlsFromStorage
import com.hulicode.feature.agent.domain.provider.model.stripAuthHeaders
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.workspace.data.local.entity.RemoteConnectionEntity
import com.hulicode.feature.workspace.data.local.entity.RemoteMountEntity
import com.hulicode.feature.workspace.domain.model.RemoteProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/** 解析自定义头 JSON（Map<String,String>）；解析失败返回 null，调用方按 fail-closed 处理。 */
private fun parseHeadersJson(raw: String?): Map<String, String>? {
    if (raw.isNullOrBlank()) return emptyMap()
    return runCatching {
        Json.parseToJsonElement(raw).jsonObject.mapValues { it.value.jsonPrimitive.content }
    }.getOrNull()
}

/** 自定义头 JSON 剥离鉴权类头后重新编码；解析失败直接清空，绝不原样带出。 */
private fun stripAuthHeadersJson(raw: String?): String {
    val parsed = parseHeadersJson(raw) ?: return ""
    val stripped = stripAuthHeaders(parsed)
    if (stripped.isEmpty()) return ""
    return buildJsonObject { stripped.forEach { (k, v) -> put(k, v) } }.toString()
}

private fun freeConcurrency(value: Int?): Int = freeConcurrencyLimit(value ?: 0)

/** Entity/DTO 的 models 列（JSON 数组或逐行）解析为列表，解析失败按空处理。 */
private fun parseModelsColumn(raw: String?): List<String> {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return emptyList()
    if (text.startsWith("[")) {
        return runCatching { Json.decodeFromString<List<String>>(text) }
            .getOrDefault(emptyList())
    }
    return text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
}

/**
 * 免费条目识别（备份侧）：免费网关主机 +（免费档案或模型锁定）。
 * 只认精确同源会漏掉带 userinfo/查询令牌的免费地址变体。
 */
private fun isFreeBackupEntry(
    vendorProfileId: String?,
    baseUrl: String,
    defaultModel: String,
    selectedModel: String,
    hasUsableKey: Boolean = false,
    id: String = ""
): Boolean = id == FREE_PROVIDER_GATE_ID ||
    (!hasUsableKey && isFreeGatewayHost(baseUrl) &&
        (vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID ||
            defaultModel.trim() == FREE_PROVIDER_MODEL ||
            selectedModel.trim() == FREE_PROVIDER_MODEL))

/**
 * 实体侧鉴权头判定：能解出并解析时只认鉴权类头（非鉴权头如 User-Agent
 * 不触发存量改写，避免误伤）；密文不可读/解析失败时 fail-closed 按带令牌算。
 */
private fun entityHasAuthHeader(stored: String): Boolean {
    if (stored.isBlank()) return false
    val plain = KeystoreCipher.decryptString(stored)
    if (plain.isBlank()) return true
    val parsed = parseHeadersJson(plain) ?: return true
    return hasAuthHeader(parsed)
}

internal fun AIProviderEntity.toDto(includeSecrets: Boolean = false): ProviderDto {
    // 存量账号供应商：无论是否勾选包含密钥，旧令牌永不导出，条目改写为免费预设。
    val legacy = isLegacyHuliGatewayProvider(
        id = id,
        baseUrl = baseUrl,
        hasToken = apiKey.isNotBlank() || apiKeys.isNotBlank() ||
            entityHasAuthHeader(customHeaders) || proxyPassword.isNotBlank() ||
            scriptParams.isNotBlank(),
        vendorProfileId = vendorProfileId,
        // 多 Key 覆盖地址纳入判定：主地址已改、覆盖仍指旧网关也算存量。
        keyBaseUrls = providerKeyBaseUrlsFromStorage(
            KeystoreCipher.decryptString(apiKeys)
        )
    )
    if (legacy) {
        return ProviderDto(
            id = id,
            name = "免费模型",
            type = "OPENAI",
            apiKey = "",
            baseUrl = FREE_PROVIDER_BASE_URL,
            defaultModel = FREE_PROVIDER_MODEL,
            models = "[\"$FREE_PROVIDER_MODEL\"]",
            selectedModel = FREE_PROVIDER_MODEL,
            isEnabled = isEnabled,
            useFullUrl = false,
            useResponseApi = false,
            useResponseWebSocket = false,
            dashboardScriptPath = "",
            dashboardRefreshInterval = dashboardRefreshInterval,
            sortOrder = sortOrder,
            multiKeyEnabled = false,
            apiKeys = "",
            scriptParams = null,
            customHeaders = null,
            proxyEnabled = false,
            proxyType = proxyType,
            proxyHost = "",
            proxyPort = 0,
            proxyUsername = "",
            proxyPassword = null,
            keySwitchStatusCodes = "",
            maxConcurrentRequests = FREE_PROVIDER_MAX_CONCURRENT_REQUESTS,
            vendorProfileId = FREE_PROVIDER_PROFILE_ID,
            secretsStripped = true
        )
    }
    val withSecrets = includeSecrets
    val freeEndpoint = isFreeBackupEntry(vendorProfileId, baseUrl, defaultModel, selectedModel, hasUsableKey = apiKey.isNotBlank() || apiKeys.isNotBlank(), id = id)
    // 免费通道（含无档案副本）导出时并发压到上限、协议开关清掉，
    // 备份文件里不留可绕过并发 2 的原始值。
    val freeChannel = freeEndpoint || isFreeConcurrencyChannelFields(
        vendorProfileId = vendorProfileId,
        type = runCatching { ProviderType.valueOf(type) }.getOrDefault(ProviderType.OPENAI),
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        selectedModel = selectedModel,
        models = parseModelsColumn(models),
        hasUsableKey = apiKey.isNotBlank() || apiKeys.isNotBlank()
        // useFullUrl/协议开关不算偏离：恢复/导出时清掉即可，判定不看它们。
    )
    return ProviderDto(
    id = id,
    name = name,
    type = type,
    // 免费条目即使勾选含密钥也不导出 Key：免费通道无 Key，条目上驻留的
    // 只可能是存量旧令牌或误填，导出即扩散。
    apiKey = if (freeEndpoint || !withSecrets) "" else KeystoreCipher.decryptStringStrict(apiKey),
    // 未含密钥时 baseUrl 的 userinfo/查询/片段令牌一并剥离，明文/自动备份不带令牌；
    // 免费条目直接收敛到预设原址，URL 内嵌令牌不带出。
    baseUrl = when {
        freeEndpoint -> FREE_PROVIDER_BASE_URL
        withSecrets -> baseUrl
        else -> BackupSecurity.stripUrlSecrets(baseUrl)
    },
    defaultModel = defaultModel,
    models = models,
    selectedModel = selectedModel,
    isEnabled = isEnabled,
    useFullUrl = if (freeChannel) false else useFullUrl,
    useResponseApi = if (freeChannel) false else useResponseApi,
    useResponseWebSocket = if (freeChannel) false else useResponseWebSocket,
    anthropicCacheBreakpoints = anthropicCacheBreakpoints,
    openaiChatCacheKey = openaiChatCacheKey,
    // freeChannel 副本（freeEndpoint=false）同样清面板脚本/脚本参数：
    // 脚本参数可能驻留旧令牌，免费通道导出不得带出。
    dashboardScriptPath = if (freeChannel) "" else dashboardScriptPath,
    dashboardRefreshInterval = dashboardRefreshInterval,
    sortOrder = sortOrder,
    multiKeyEnabled = if (freeEndpoint) false else multiKeyEnabled,
    apiKeys = if (freeEndpoint || !withSecrets) "" else KeystoreCipher.decryptStringStrict(apiKeys),
    keyRotationStrategy = keyRotationStrategy,
    keyFailoverThreshold = keyFailoverThreshold,
    keyCooldownMinutes = keyCooldownMinutes,
    scriptParams = if (freeChannel || !withSecrets) null else KeystoreCipher.decryptStringStrict(scriptParams),
    // 自定义头与代理密码同属密钥：未含密钥时剥离为 null，还原侧保留本地值不清掉；
    // 代理的非密字段（开关/类型/主机/端口/用户名）始终带走，还原不丢代理配置。
    customHeaders = if (!withSecrets) null else {
        val plain = KeystoreCipher.decryptStringStrict(customHeaders)
        if (freeEndpoint || freeChannel) stripAuthHeadersJson(plain) else plain
    },
    // 免费条目清代理整组导出：代理凭据不随备份扩散，主机/端口也不残留。
    proxyEnabled = if (freeEndpoint || freeChannel) false else proxyEnabled,
    proxyType = proxyType,
    proxyHost = if (freeEndpoint || freeChannel) "" else proxyHost,
    proxyPort = if (freeEndpoint || freeChannel) 0 else proxyPort,
    proxyUsername = if (freeEndpoint || freeChannel) "" else proxyUsername,
    proxyPassword = if (freeEndpoint || freeChannel) null
        else if (withSecrets) KeystoreCipher.decryptStringStrict(proxyPassword) else null,
    keySwitchStatusCodes = keySwitchStatusCodes,
    maxConcurrentRequests = if (freeChannel) {
        freeConcurrency(maxConcurrentRequests)
    } else {
        maxConcurrentRequests.coerceIn(0, 1024)
    },
    vendorProfileId = vendorProfileId,
    secretsStripped = !withSecrets
    )
}

/** 备份里的 ProviderDto → Entity；导入时若密钥段被剥离（apiKey 空且 secretsStripped=true），保留本地已有 key。 */
internal fun ProviderDto.toEntity(existing: AIProviderEntity? = null): AIProviderEntity {
    // 旧备份里的存量账号供应商：令牌不复活，条目改写为免费预设，
    // 也不保留本地已有 Key/请求头（防与旧令牌组合生效）。
    val dtoHeaders = parseHeadersJson(customHeaders)
    val legacy = isLegacyHuliGatewayProvider(
        id = id,
        baseUrl = baseUrl,
        hasToken = apiKey.isNotBlank() || !apiKeys.isNullOrBlank() ||
            (dtoHeaders?.let { hasAuthHeader(it) } ?: !customHeaders.isNullOrBlank()) ||
            !proxyPassword.isNullOrBlank() || !scriptParams.isNullOrBlank(),
        vendorProfileId = vendorProfileId,
        keyBaseUrls = providerKeyBaseUrlsFromStorage(apiKeys.orEmpty())
    )
    if (legacy) {
        return AIProviderEntity(
            id = id,
            name = "免费模型",
            type = "OPENAI",
            apiKey = "",
            multiKeyEnabled = false,
            apiKeys = "",
            maxConcurrentRequests = FREE_PROVIDER_MAX_CONCURRENT_REQUESTS,
            baseUrl = FREE_PROVIDER_BASE_URL,
            defaultModel = FREE_PROVIDER_MODEL,
            models = "[\"$FREE_PROVIDER_MODEL\"]",
            selectedModel = FREE_PROVIDER_MODEL,
            isEnabled = isEnabled,
            useFullUrl = false,
            useResponseApi = false,
            useResponseWebSocket = false,
            dashboardScriptPath = "",
            dashboardRefreshInterval = dashboardRefreshInterval ?: 5,
            sortOrder = sortOrder ?: 0,
            customHeaders = "",
            proxyEnabled = false,
            proxyType = proxyType ?: "HTTP",
            proxyHost = "",
            proxyPort = 0,
            proxyUsername = "",
            proxyPassword = "",
            scriptParams = "",
            vendorProfileId = FREE_PROVIDER_PROFILE_ID
        )
    }
    val freeEndpoint = isFreeBackupEntry(vendorProfileId, baseUrl, defaultModel, selectedModel, hasUsableKey = apiKey.isNotBlank() || !apiKeys.isNullOrBlank(), id = id)
    // 保留本地 Key 的前提：端点同源且类型不变。恶意备份只改 baseUrl（不带 Key）
    // 时若仍保留本地 Key，下一次请求就会把 Key 发到第三方——此时宁可清空 Key。
    val sameEndpoint = existing != null && existing.type == type &&
        BackupSecurity.sameOrigin(existing.baseUrl, baseUrl)
    val keepExistingKey = !freeEndpoint && secretsStripped && apiKey.isBlank() && sameEndpoint
    val keepExistingKeys = !freeEndpoint && secretsStripped && apiKeys.isNullOrBlank() && sameEndpoint
    val keepExistingScriptParams = !freeEndpoint && secretsStripped && scriptParams == null && sameEndpoint &&
        // 免费通道不保留本地脚本参数（可能驻留旧令牌），与导出侧口径一致。
        !isFreeConcurrencyChannelFields(
            vendorProfileId = vendorProfileId,
            type = runCatching { ProviderType.valueOf(type) }.getOrDefault(ProviderType.OPENAI),
            baseUrl = baseUrl,
            defaultModel = defaultModel,
            selectedModel = selectedModel,
            models = parseModelsColumn(models),
            hasUsableKey = apiKey.isNotBlank() || !apiKeys.isNullOrBlank()
        ) &&
        (existing?.dashboardScriptPath.orEmpty() == dashboardScriptPath.orEmpty())
    // 自定义头/代理密码被剥离（null）时保留本地已有值，不因还原被清掉；
    // 前提仍是端点同源，改 baseUrl 的备份不得带走本地头/密码外发。
    // 代理非密字段为 null（旧备份无此字段）时整组保留本地代理配置。
    val keepExistingHeaders = customHeaders == null && sameEndpoint
    val hasProxyFields = proxyEnabled != null || proxyHost != null || proxyPort != null
    val sameProxyIdentity = existing != null && hasProxyFields &&
        existing.proxyType == (proxyType ?: existing.proxyType) &&
        existing.proxyHost.equals(proxyHost.orEmpty(), ignoreCase = true) &&
        existing.proxyPort == (proxyPort ?: 0) &&
        existing.proxyUsername == proxyUsername.orEmpty()
    val keepExistingProxyPassword = !freeEndpoint && proxyPassword == null && sameEndpoint &&
        (!hasProxyFields || sameProxyIdentity)
    // 恢复侧同样清洗免费通道：备份里的原始并发（0/256）、Responses/
    // WebSocket 开关、完整 URL 都不能原样落库绕过并发 2 与协议钉扎。
    val freeChannel = isFreeConcurrencyChannelFields(
        vendorProfileId = vendorProfileId,
        type = runCatching { ProviderType.valueOf(type) }.getOrDefault(ProviderType.OPENAI),
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        selectedModel = selectedModel,
        models = parseModelsColumn(models),
        hasUsableKey = apiKey.isNotBlank() || !apiKeys.isNullOrBlank() ||
            keepExistingKey || keepExistingKeys
    )
    return AIProviderEntity(
        id = id,
        name = name,
        type = type,
        // 免费条目还原即时清理：备份带来的与本地保留的 Key 都不复活，
        // 不等下次启动迁移才清。
        apiKey = when {
            freeEndpoint -> ""
            keepExistingKey -> existing!!.apiKey
            else -> KeystoreCipher.encryptStringStrict(apiKey)
        },
        baseUrl = if (freeEndpoint) FREE_PROVIDER_BASE_URL else baseUrl,
        defaultModel = defaultModel,
        models = models,
        selectedModel = selectedModel,
        isEnabled = isEnabled,
        useFullUrl = if (freeChannel) false else useFullUrl,
        useResponseApi = if (freeChannel) false else useResponseApi,
        useResponseWebSocket = if (freeChannel) false else useResponseWebSocket ?: false,
        anthropicCacheBreakpoints = anthropicCacheBreakpoints ?: true,
        openaiChatCacheKey = openaiChatCacheKey ?: false,
        // freeChannel 副本同样清面板脚本/脚本参数，备份带来的旧令牌不复活。
        dashboardScriptPath = if (freeChannel) "" else dashboardScriptPath ?: "",
        dashboardRefreshInterval = dashboardRefreshInterval ?: 5,
        sortOrder = sortOrder ?: 0,
        multiKeyEnabled = if (freeEndpoint) false else multiKeyEnabled ?: false,
        apiKeys = when {
            freeEndpoint -> ""
            keepExistingKeys -> existing!!.apiKeys
            else -> KeystoreCipher.encryptStringStrict(apiKeys ?: "")
        },
        keyRotationStrategy = keyRotationStrategy ?: "SEQUENTIAL",
        keyFailoverThreshold = keyFailoverThreshold ?: 2,
        keyCooldownMinutes = keyCooldownMinutes ?: 5,
        scriptParams = when {
            freeChannel -> ""
            keepExistingScriptParams -> existing!!.scriptParams
            else -> KeystoreCipher.encryptStringStrict(scriptParams ?: "")
        },
        keySwitchStatusCodes = keySwitchStatusCodes ?: "",
        maxConcurrentRequests = if (freeChannel) {
            freeConcurrency(maxConcurrentRequests)
        } else {
            (maxConcurrentRequests ?: DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS)
                .coerceIn(0, 1024)
        },
        vendorProfileId = vendorProfileId,
        customHeaders = when {
            // 免费条目：备份带来的与本地保留的鉴权类头都剥离。
            (freeEndpoint || freeChannel) && keepExistingHeaders -> KeystoreCipher.encryptStringStrict(
                stripAuthHeadersJson(KeystoreCipher.decryptStringStrict(existing!!.customHeaders))
            )
            freeEndpoint || freeChannel ->
                KeystoreCipher.encryptStringStrict(stripAuthHeadersJson(customHeaders))
            keepExistingHeaders -> existing!!.customHeaders
            else -> KeystoreCipher.encryptStringStrict(customHeaders ?: "")
        },
        // 免费条目清代理整组：备份带来的与本地保留的代理配置都不复活。
        proxyEnabled = if (freeEndpoint || freeChannel) false
            else if (hasProxyFields) proxyEnabled ?: false else existing?.proxyEnabled ?: false,
        proxyType = if (hasProxyFields) proxyType ?: "HTTP" else existing?.proxyType ?: "HTTP",
        proxyHost = if (freeEndpoint || freeChannel) ""
            else if (hasProxyFields) proxyHost.orEmpty() else existing?.proxyHost.orEmpty(),
        proxyPort = if (freeEndpoint || freeChannel) 0
            else if (hasProxyFields) proxyPort ?: 0 else existing?.proxyPort ?: 0,
        proxyUsername = if (freeEndpoint || freeChannel) ""
            else if (hasProxyFields) proxyUsername.orEmpty() else existing?.proxyUsername.orEmpty(),
        proxyPassword = if (freeEndpoint || freeChannel) ""
            else if (keepExistingProxyPassword && !freeChannel) existing?.proxyPassword.orEmpty()
            else KeystoreCipher.encryptStringStrict(proxyPassword ?: "")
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
    id, name, protocol.name, host, port,
    // 旧数据 username 可能是 ibssh_ token 本身：未含密钥时不带走，
    // 含密钥时归位到 authData，username 只留占位名。
    if (username.startsWith("ibssh_")) "instabox" else username,
    if (username.startsWith("ibssh_")) "NONE" else authType,
    if (includeSecrets) {
        if (username.startsWith("ibssh_") && authData.isBlank()) username
        else KeystoreCipher.decryptStringStrict(authData)
    } else "",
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
    // InstaBox token：旧备份可能把 ibssh_ token 放在 username 明文里，
    // 还原时归位到加密 authData，username 只留占位名；NONE 与 PASSWORD
    // 同样加密落盘（此前 NONE 还原后明文驻留 Room）。
    val usernameIsToken = username.startsWith("ibssh_")
    val effectiveAuthType = if (usernameIsToken) "NONE" else authType
    val effectiveAuthData = if (usernameIsToken && authData.isBlank()) username else authData
    return RemoteConnectionEntity(
        id, name, parsed, host, port,
        if (usernameIsToken) "instabox" else username, effectiveAuthType,
        if (keepAuth && !usernameIsToken) existing!!.authData else if (
            effectiveAuthType.equals("PASSWORD", ignoreCase = true) ||
            effectiveAuthType.equals("NONE", ignoreCase = true)
        ) KeystoreCipher.encryptStringStrict(effectiveAuthData) else effectiveAuthData,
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
    repoPath = repoPath, repoOwnerSessionId = repoOwnerSessionId,
    extraRepoPaths = SessionRepoBindings.decode(extraRepoPaths)
)

internal fun ChatSessionDto.toEntity() = ChatSessionEntity(
    id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
    mode = mode, modeBeforePlan = modeBeforePlan, reasoningEffort = reasoningEffort, fastMode = fastMode, providerId = providerId,
    model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
    workflowId = workflowId, workflowState = workflowState,
    backendInstanceId = backendInstanceId, workspaceId = workspaceId,
    repoPath = repoPath, repoOwnerSessionId = repoOwnerSessionId,
    extraRepoPaths = SessionRepoBindings.encode(extraRepoPaths)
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
    put("failures", failures)
}
