package com.hulicode.feature.backup.domain

import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.permission.PermissionDecision
import com.hulicode.feature.agent.domain.permission.PermissionRule

/**
 * 备份还原安全纯逻辑：tar 清单扫描结果、类别推导、高危判定、明文密钥检测、远端地址校验。
 *
 * 原则：预览与门控以 tar 实际清单 + metadata 实际内容为准，不信任 metadata 的
 * includes* 自报标记——恶意备份可以把标记写成 false 却在数据段里塞 MCP/权限/凭证，
 * 也可以在 metadata 之外塞 plugins/、workspaces/ 条目。
 */

/** tar 清单扫描结果（预览/导入第一遍只读清单与 metadata，不写任何数据）。 */
data class BackupTarScan(
    val entryCount: Int = 0,
    val totalBytes: Long = 0,
    /** workspaces/<name>/ 下实际文件数（以条目为准，不信 metadata.workspaces）。 */
    val workspaceFiles: Map<String, Int> = emptyMap(),
    /** plugins/<id>/ 区段实际出现的插件 id。 */
    val pluginIds: Set<String> = emptySet(),
    val hasSessions: Boolean = false,
    val hasMessages: Boolean = false,
    val hasTodos: Boolean = false,
    val hasLegacySnapshot: Boolean = false,
    /** 不认识的条目数（忽略但计入总量限制与预览提示）。 */
    val unknownEntries: Int = 0,
    /** 工作区区段中按名判定为秘密文件（.env/.npmrc/id_* 等）的条目数；明文导入据此拒绝。 */
    val sensitiveWorkspaceFiles: Int = 0,
    val groupChatFiles: Int = 0,
    val appearanceAssets: Int = 0,
    val sshKeyFiles: Int = 0,
    val sessionAttachments: Int = 0
) {
    val hasChatHistory: Boolean get() = hasSessions || hasMessages || hasTodos
}

object BackupSecurity {

    /** tar 解压总量上限（防 zip bomb 撑爆存储）；工作区备份再大也应远低于此。 */
    const val MAX_TOTAL_BYTES: Long = 4L * 1024 * 1024 * 1024
    const val MAX_ENTRY_COUNT: Int = 200_000
    /** metadata.json / snapshot.json 单条上限（全量读入内存解析）。 */
    const val MAX_METADATA_BYTES: Long = 64L * 1024 * 1024
    /** jsonl 单行上限。 */
    const val MAX_JSONL_LINE_BYTES: Int = 16 * 1024 * 1024
    /** 解密/物化临时文件上限（略高于 tar 总量，含 gzip 冗余）。 */
    const val MAX_PREPARED_BYTES: Long = 4L * 1024 * 1024 * 1024 + 64L * 1024 * 1024

    /** 超限抛 [BackupCorruptedException]；[entrySize] 为当前条目声明大小（-1 未知）。 */
    fun checkTarBudget(entryCount: Int, totalBytes: Long) {
        if (entryCount > MAX_ENTRY_COUNT || totalBytes > MAX_TOTAL_BYTES) {
            throw BackupCorruptedException()
        }
    }

    /**
     * 备份中实际存在数据的类别：以 metadata 实际列表 + tar 实际条目为准，
     * 不看 includes* 标记（标记与内容不一致时按内容处理，预览如实展示）。
     */
    fun availableCategories(meta: BackupMetadata, scan: BackupTarScan): Set<RestoreCategory> {
        val categories = mutableSetOf<RestoreCategory>()
        if (meta.providers.isNotEmpty()) categories += RestoreCategory.PROVIDERS
        if (meta.modelParameters.isNotEmpty() || meta.modelReasoningEfforts.isNotEmpty() ||
            meta.subagentTiers.isNotEmpty()
        ) categories += RestoreCategory.MODEL_PARAMETERS
        if (meta.remoteConnections.isNotEmpty() || meta.remoteMounts.isNotEmpty()) {
            categories += RestoreCategory.REMOTE_CONNECTIONS
        }
        if (meta.mcpServers.isNotEmpty()) categories += RestoreCategory.MCP_SERVERS
        if (meta.globalPermissionRules.isNotEmpty()) categories += RestoreCategory.PERMISSION_RULES
        if (meta.skills.isNotEmpty() || meta.disabledSkills.isNotEmpty()) categories += RestoreCategory.SKILLS
        if (meta.memoryFiles.isNotEmpty()) categories += RestoreCategory.MEMORY
        if (meta.promptFiles.isNotEmpty() || meta.agentDefinitions.isNotEmpty()) categories += RestoreCategory.PROMPTS
        if (meta.plugins.isNotEmpty() || scan.pluginIds.isNotEmpty()) categories += RestoreCategory.PLUGINS
        if (hasAppSettings(meta)) categories += RestoreCategory.APP_SETTINGS
        if (meta.gitCredentials.isNotEmpty() || meta.genericCredentials.isNotEmpty()) {
            categories += RestoreCategory.CREDENTIALS
        }
        if (scan.hasChatHistory) categories += RestoreCategory.CHAT_HISTORY
        if (scan.workspaceFiles.isNotEmpty()) categories += RestoreCategory.WORKSPACE_FILES
        if (scan.groupChatFiles > 0) categories += RestoreCategory.GROUP_CHAT
        if (scan.appearanceAssets > 0) categories += RestoreCategory.APPEARANCE_ASSETS
        if (meta.backupTargets.isNotEmpty()) categories += RestoreCategory.BACKUP_TARGETS
        if (meta.sshHostKeys.isNotEmpty() || meta.sshLoginKeys.isNotEmpty() || scan.sshKeyFiles > 0) {
            categories += RestoreCategory.SSH_KEYS
        }
        if (meta.imBridge != null && (meta.imBridge.configJson.isNotBlank() ||
                meta.imBridge.bindingsJson.isNotBlank() || meta.imBridge.secrets.isNotEmpty())
        ) categories += RestoreCategory.IM_BRIDGE
        if (scan.sessionAttachments > 0) categories += RestoreCategory.SESSION_ATTACHMENTS
        if (meta.autoBackup != null) categories += RestoreCategory.BACKUP_SETTINGS
        return categories
    }

    /**
     * 高危类别：还原后可能执行命令（MCP stdio/插件/技能/提示词）、放宽权限
     * （授权规则/AUTO 模式）、覆盖文件（工作区）或写入他人凭证/远程连接。
     * 预览默认不勾选，用户勾选后还原前需二次确认。
     */
    fun highRiskCategories(meta: BackupMetadata, scan: BackupTarScan): Set<RestoreCategory> {
        val available = availableCategories(meta, scan)
        val high = mutableSetOf<RestoreCategory>()
        listOf(
            RestoreCategory.MCP_SERVERS,
            RestoreCategory.PERMISSION_RULES,
            RestoreCategory.CREDENTIALS,
            RestoreCategory.PLUGINS,
            RestoreCategory.REMOTE_CONNECTIONS,
            RestoreCategory.WORKSPACE_FILES,
            RestoreCategory.SKILLS,
            // 记忆还原后进入系统提示词摘要，属持久指令注入面，按高危默认不勾选。
            RestoreCategory.MEMORY,
            RestoreCategory.PROMPTS,
            // 群聊智能体设定属持久指令面；备份目标/SSH 密钥/IM 桥接是
            // 凭据与信任根，还原默认不勾、二次确认。
            RestoreCategory.GROUP_CHAT,
            RestoreCategory.BACKUP_TARGETS,
            RestoreCategory.SSH_KEYS,
            RestoreCategory.IM_BRIDGE,
            RestoreCategory.SESSION_ATTACHMENTS
        ).forEach { if (it in available) high += it }
        // 应用设置本身不高危，但带 AUTO 权限模式时按高危处理。
        // goalProMode 同理：开启后目标运行遇错自动重试直到完成，属
        // 自主执行面，恶意备份默认勾选即可悄悄打开，必须二次确认。
        if (RestoreCategory.APP_SETTINGS in available &&
            (hasAutoPermissionMode(meta) || meta.extraGeneralSettings?.goalProMode == true)
        ) {
            high += RestoreCategory.APP_SETTINGS
        }
        // 自动备份设置带口令时按高危处理：还原会把备份里的口令设为
        // 本机自动备份口令，攻击者随后拿到自动备份即可用已知口令解密。
        if (RestoreCategory.BACKUP_SETTINGS in available &&
            !meta.autoBackup?.password.isNullOrBlank()
        ) {
            high += RestoreCategory.BACKUP_SETTINGS
        }
        // 供应商带密钥、自定义 baseUrl 或仪表盘脚本时可把流量/Key 劫持到第三方，按高危处理。
        // 尤其 secretsStripped 备份会保留本地已有 Key：只改 baseUrl 不带 Key 同样能外发本地 Key，
        // 不能因为备份里 apiKey 为空就默认勾选。
        if (RestoreCategory.PROVIDERS in available &&
            meta.providers.any {
                it.apiKey.isNotBlank() || !it.apiKeys.isNullOrBlank() ||
                    it.baseUrl.isNotBlank() || !it.dashboardScriptPath.isNullOrBlank()
            }
        ) {
            high += RestoreCategory.PROVIDERS
        }
        // 远程连接改 host 后保留本地密码同样外发；连接本身已在高危名单中。
        // 应用设置带代理/推送 webhook/容器配置时可改流量出口，按高危处理；
        // 执行模式/激活后端决定命令在哪里执行（本地容器 vs 远程 SSH），
        // 与容器 profile 的 extraArgs/extraBindings 同属执行面，同样高危：
        // 此前只看容器配置，恶意备份只改 executionMode/activeBackendId
        // 即可在默认勾选下把后续命令切到远程后端执行。
        if (RestoreCategory.APP_SETTINGS in available &&
            (meta.proxyConfig != null || meta.pushNotification != null || meta.containerConfig != null ||
                meta.disableSafetyInterception ||
                meta.executionMode != null || !meta.activeBackendId.isNullOrBlank())
        ) {
            high += RestoreCategory.APP_SETTINGS
        }
        return high
    }

    /**
     * 还原后无法靠回滚完全退回的类别（副作用在备份数据之外）：
     * 插件区段由插件在 import.finished 自行写回真实路径；凭证还原前
     * 撤销的容器 env 注入不会自动恢复；MCP OAuth 令牌按授权服务器绑定、
     * 不随配置回滚；应用设置新增的容器 profile 与后端切换只能部分退回；
     * 工作区还原可能新建工作区目录。预览须在还原前明确提示并确认，
     * 不能只在失败日志里说「已回滚」。
     */
    fun nonRollbackableCategories(meta: BackupMetadata, scan: BackupTarScan): Set<RestoreCategory> {
        val available = availableCategories(meta, scan)
        return available intersect setOf(
            RestoreCategory.PLUGINS,
            RestoreCategory.CREDENTIALS,
            RestoreCategory.MCP_SERVERS,
            RestoreCategory.APP_SETTINGS,
            RestoreCategory.WORKSPACE_FILES,
            RestoreCategory.GROUP_CHAT,
            RestoreCategory.SSH_KEYS,
            RestoreCategory.IM_BRIDGE
        )
    }

    /**
     * 备份是否实际携带应用设置：自报标记为真，或任一设置字段带非默认内容。
     * 只信自报标记时，恶意备份可把 includesAppSettings 写成 false 却塞代理/
     * AUTO 模式/推送 webhook，绕过类别预览与高危门控；反之标记为假且字段
     * 全是默认值（未勾选应用设置的正常导出）不算携带，还原不得拿默认值覆盖本地。
     */
    fun hasAppSettings(meta: BackupMetadata): Boolean =
        meta.includesAppSettings ||
            meta.themeMode != null || meta.themePresetId != null || meta.dynamicColorEnabled ||
            meta.fontMode != null || meta.fontScale != 1f || meta.fontLineHeightScale != 1f ||
            meta.keepaliveEnabled || meta.liveNotificationEnabled || meta.screenOnEnabled ||
            meta.screenCaptureBlocked == false ||
            meta.agentSoundEnabled || meta.approvalNotificationEnabled ||
            !meta.autoRemoveStaleModels ||
            meta.startupSessionMode != null || meta.defaultSessionMode != null ||
            meta.firstByteTimeoutSec != 300 || meta.streamIdleTimeoutSec != 300 ||
            meta.maxNetworkRetries != 6 || meta.retryBaseDelaySec != 1 ||
            meta.retryMaxDelaySec != 10 || meta.enterToSend ||
            meta.compactionThresholdPercent != 90 || meta.sendFileMaxSizeMb != 100 ||
            meta.deleteExternalWorkspaceSessions || meta.logLevel != null ||
            meta.visionProviderId.isNotBlank() || meta.visionModel.isNotBlank() ||
            meta.compactionProviderId.isNotBlank() || meta.compactionModel.isNotBlank() ||
            meta.syncSettings != null ||
            meta.defaultProviderId.isNotBlank() || meta.defaultModel.isNotBlank() ||
            meta.titleProviderId.isNotBlank() || meta.titleModel.isNotBlank() ||
            meta.imageGenProviderId.isNotBlank() || meta.imageGenModel.isNotBlank() ||
            meta.languageTag != null || meta.disableSafetyInterception ||
            meta.backgroundAlpha != null || meta.pushNotification != null ||
            !meta.updateAutoCheckEnabled || meta.updateChannel != "STABLE" ||
            meta.sftpChannelLimit != 3 || !meta.sandboxKeepaliveEnabled ||
            !meta.remoteSystemStatsEnabled ||
            meta.executionMode != null || meta.activeBackendId != null ||
            meta.containerConfig != null || meta.proxyConfig != null ||
            meta.navBarStyle != null || meta.extraGeneralSettings != null

    /** 还原会话权限模式降级：AUTO 一律降为 BUILD，modeBeforePlan 中的 AUTO 一并清除。 */
    fun downgradeAutoMode(mode: String, modeBeforePlan: String?): Pair<String, String?> =
        (if (mode.equals("AUTO", ignoreCase = true)) "BUILD" else mode) to
            modeBeforePlan?.takeUnless { it.equals("AUTO", ignoreCase = true) }

    /**
     * 导出口令长度下限/上限（字符数，NFC 规范化后计）；导入旧备份不受下限限制。
     * 文件头带 key-check 可离线确认口令，8 位在 600k 迭代下仍可被字典/
     * 暴力攻破，新备份下限提升到 12 位。
     */
    const val MIN_EXPORT_PASSWORD_LENGTH: Int = 12
    const val MAX_EXPORT_PASSWORD_LENGTH: Int = 1024

    /** 非空导出口令是否合规：太短易被离线爆破，太长放大 PBKDF2/NFC 处理成本。 */
    fun isValidExportPassword(password: CharArray): Boolean {
        if (password.isEmpty()) return false
        val normalized = BackupCrypto.normalizePassword(password)
        return normalized.size in MIN_EXPORT_PASSWORD_LENGTH..MAX_EXPORT_PASSWORD_LENGTH
    }

    /** 备份是否试图把会话权限模式设为 AUTO（最高权限）。 */
    fun hasAutoPermissionMode(meta: BackupMetadata): Boolean =
        meta.defaultSessionMode.equals("AUTO", ignoreCase = true) ||
            meta.startupSessionMode.equals("AUTO", ignoreCase = true)

    /** 预览默认勾选：全部可用类别减去高危类别。 */
    fun defaultSelectedCategories(meta: BackupMetadata, scan: BackupTarScan): Set<RestoreCategory> =
        availableCategories(meta, scan) - highRiskCategories(meta, scan)

    /** metadata 各列表条数上限（64MB 元数据可塞数十万条，逐条落库即 DoS）。 */
    const val MAX_METADATA_ITEMS: Int = 10_000
    const val MAX_CONFIG_FILES: Int = 2_000
    const val MAX_CONFIG_FILE_BYTES: Int = 2 * 1024 * 1024
    const val MAX_CONFIG_TOTAL_BYTES: Long = 32L * 1024 * 1024
    /** 单个记忆文件上限，与 MemoryParser.MAX_FILE_BYTES 一致。 */
    const val MAX_MEMORY_FILE_BYTES: Int = 256 * 1024
    /** jsonl 总行数上限（会话/消息/待办合计）。 */
    const val MAX_JSONL_ROWS: Int = 2_000_000

    /** metadata 列表规模校验：超限抛 [BackupCorruptedException]，在写任何数据前拒绝。 */
    fun checkMetadataLimits(meta: BackupMetadata) {
        val counts = listOf(
            meta.providers.size, meta.remoteConnections.size, meta.remoteMounts.size,
            meta.mcpServers.size, meta.globalPermissionRules.size, meta.modelParameters.size,
            meta.modelReasoningEfforts.size, meta.subagentTiers.size, meta.plugins.size,
            meta.gitCredentials.size, meta.genericCredentials.size, meta.workspaces.size,
            meta.disabledSkills.size, meta.exportWarnings.size,
            meta.backupTargets.size, meta.sshHostKeys.size, meta.sshLoginKeys.size,
            meta.imBridge?.secrets?.size ?: 0
        )
        if (counts.any { it > MAX_METADATA_ITEMS }) throw BackupCorruptedException()
        val configFiles = meta.skills + meta.agentDefinitions
        if (configFiles.size + meta.promptFiles.size + meta.memoryFiles.size > MAX_CONFIG_FILES) throw BackupCorruptedException()
        var configBytes = 0L
        for (file in configFiles) {
            val bytes = file.content.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_CONFIG_FILE_BYTES) throw BackupCorruptedException()
            configBytes += bytes
        }
        for (file in meta.promptFiles) {
            val bytes = file.content.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_CONFIG_FILE_BYTES) throw BackupCorruptedException()
            configBytes += bytes
        }
        for (file in meta.memoryFiles) {
            val bytes = file.content.toByteArray(Charsets.UTF_8).size
            // 与记忆解析上限一致：超限文件还原后也读不了，直接拒绝整包。
            if (bytes > MAX_MEMORY_FILE_BYTES) throw BackupCorruptedException()
            configBytes += bytes
        }
        if (configBytes > MAX_CONFIG_TOTAL_BYTES) throw BackupCorruptedException()
        // MCP env/headers 条目数限量，防单 server 塞爆配置。
        if (meta.mcpServers.any { it.env.size > 256 || it.headers.size > 256 || it.args.size > 256 }) {
            throw BackupCorruptedException()
        }
        // 容器 profile 数与 env/参数条目限量（与导出侧同一上限）。
        val profiles = meta.containerConfig?.customProfiles.orEmpty()
        if (profiles.size > MAX_METADATA_ITEMS ||
            profiles.any { it.env.size > 256 || it.extraArgs.size > 256 || it.extraBindings.size > 256 }
        ) {
            throw BackupCorruptedException()
        }
    }

    /**
     * 两个 baseUrl 是否同源（scheme+host+有效端口）。保留本地 Key 时必须同源，
     * 否则恶意备份只改 baseUrl 即可把本地 Key 发到第三方。空 baseUrl 视为默认端点，
     * 仅与空值同源。
     */
    fun sameOrigin(a: String?, b: String?): Boolean {
        fun origin(url: String?): String? {
            val trimmed = url?.trim().orEmpty()
            if (trimmed.isEmpty()) return ""
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase() ?: return null
            val port = when {
                uri.port != -1 -> uri.port
                scheme == "https" -> 443
                scheme == "http" -> 80
                else -> -1
            }
            return "$scheme://$host:$port"
        }
        val oa = origin(a); val ob = origin(b)
        return oa != null && oa == ob
    }

    /**
     * 明文备份是否实际携带凭证/密钥（不看 includes* 标记看内容）：
     * Git/通用凭证、供应商 API Key、远程连接密码、私钥口令、代理密码、
     * MCP env/headers 值、推送 webhook/SMTP 密码。命中时明文导入直接拒绝。
     */
    /**
     * 明文备份（自动备份/无口令导出/单会话导出）聊天记录脱敏：正文与
     * 思考里的内嵌令牌、toolArgs、toolCallsJson 里的敏感键
     * （manageCredentials secret 等）一律掩码。聊天是明文备份最容易
     * 绕过口令门带出密钥的通道（用户粘贴的密钥、工具参数），此前
     * 明文扫描只扫 metadata 不扫聊天。加密备份不走这里，保留原文。
     * thinkingBlocksJson/signature 为 provider 原样快照，明文导出时
     * 整体丢弃（可能内嵌工具参数，且无签名回放价值）。
     */
    fun redactMessageForPlaintext(dto: AgentMessageDto): AgentMessageDto {
        val redact = com.hulicode.core.util.LogRedactor::redactInlineSecrets
        return dto.copy(
            content = redact(dto.content),
            toolCallsJson = dto.toolCallsJson?.let(::redactToolCallsJson),
            toolArgs = dto.toolArgs?.let { raw ->
                val toolName = dto.toolName
                val parsed = runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(raw)
                        as? kotlinx.serialization.json.JsonObject
                }.getOrNull()
                if (parsed != null && toolName != null) {
                    com.hulicode.feature.agent.domain.permission.SensitiveToolArguments
                        .redact(toolName, parsed).toString()
                } else {
                    redact(raw)
                }
            },
            reasoning = dto.reasoning?.let(redact),
            signature = null,
            thinkingBlocksJson = null,
            // 附件元数据同样是密钥/路径载体：localPath 是设备绝对路径且
            // 附件文件本身不进备份（还原后无用），externalSelectionToken
            // 是外部会话选择令牌，明文备份一律清掉；其余字符串脱敏。
            attachmentsJson = dto.attachmentsJson?.let(::redactAttachmentsJsonForPlaintext)
        )
    }

    /** 附件 JSON 明文脱敏：清 localPath/外部选择令牌，其余字符串值内嵌令牌掩码。 */
    internal fun redactAttachmentsJsonForPlaintext(raw: String): String {
        val redact = com.hulicode.core.util.LogRedactor::redactInlineSecrets
        val element = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw)
        }.getOrNull() ?: return redact(raw)
        if (element !is kotlinx.serialization.json.JsonArray) return redact(raw)
        val cleared = element.map { item ->
            if (item !is kotlinx.serialization.json.JsonObject) {
                item
            } else {
                kotlinx.serialization.json.JsonObject(
                    item.mapValues { (key, value) ->
                        when {
                            key == "localPath" ->
                                kotlinx.serialization.json.JsonPrimitive("")
                            key == "externalSelectionToken" ->
                                kotlinx.serialization.json.JsonNull
                            value is kotlinx.serialization.json.JsonPrimitive &&
                                value.isString ->
                                kotlinx.serialization.json.JsonPrimitive(redact(value.content))
                            else -> value
                        }
                    }
                )
            }
        }
        return kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.json.JsonArray.serializer(),
            kotlinx.serialization.json.JsonArray(cleared)
        )
    }

    /**
     * 会话明文脱敏：标题、路径与 workflowState 都可能含用户粘贴的令牌
     * （路径段里嵌 token、workflow 状态 JSON 里存工具参数）。
     * 普通路径不含令牌形态时原样保留，还原的工作区归位不受影响。
     */
    fun redactSessionForPlaintext(dto: ChatSessionDto): ChatSessionDto {
        val redact = com.hulicode.core.util.LogRedactor::redactInlineSecrets
        return dto.copy(
            title = redact(dto.title),
            workspacePath = redactIncidentalSecrets(dto.workspacePath),
            repoPath = dto.repoPath?.let(::redactIncidentalSecrets),
            workflowState = dto.workflowState?.let(redact),
            providerId = dto.providerId?.let(::redactIncidentalSecrets),
            model = dto.model?.let(::redactIncidentalSecrets)
        )
    }

    /** 待办标题/描述明文备份时脱敏。 */
    fun redactTodoForPlaintext(dto: TodoItemDto): TodoItemDto = dto.copy(
        subject = com.hulicode.core.util.LogRedactor.redactInlineSecrets(dto.subject),
        description = com.hulicode.core.util.LogRedactor.redactInlineSecrets(dto.description)
    )

    /** toolCallsJson（List<ToolCall>）逐条脱敏；解析失败时退回内嵌形态脱敏。 */
    internal fun redactToolCallsJson(raw: String): String {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val calls = runCatching {
            json.decodeFromString<List<com.hulicode.feature.agent.domain.tool.ToolCall>>(raw)
        }.getOrNull() ?: return com.hulicode.core.util.LogRedactor.redactInlineSecrets(raw)
        val redacted = calls.map { call ->
            call.copy(
                arguments = com.hulicode.feature.agent.domain.permission
                    .SensitiveToolArguments.redactArguments(call.name, call.arguments)
            )
        }
        return json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(
                com.hulicode.feature.agent.domain.tool.ToolCall.serializer()
            ),
            redacted
        )
    }

    /**
     * 明文备份的配置文件脱敏：skills / prompts（含子代理定义）/ memory
     * 文件正文里内嵌的令牌一律掩码后写出，不再因一个文件里有令牌就整包
     * 拒绝明文导出。路径不动（还原靠路径定位，路径本身不是密钥载体）；
     * 加密备份不走这里，保留原文。脱敏后仍由 [plaintextSecretsPresent]
     * 复扫兜底，其余类别（凭证/供应商密钥等）命中仍拒绝明文导出。
     */
    /**
     * 附带字符串字段（名称/路径/主机/模型名等）里的明确令牌形态：
     * 已知前缀、Bearer、键值赋值、URL 凭据、私钥头。用窄模式而非
     * LogRedactor 的裸高熵规则，避免把长模型名/路径段误判成令牌掩掉。
     */
    private val INCIDENTAL_SECRET_PATTERNS = listOf(
        Regex("(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}"),
        Regex("(?i)(?:api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|passphrase|token|private[_-]?key|client[_-]?secret)\\s*[:=]\\s*[^\\s\"',}&]+"),
        Regex("\\b(?:sk|gh[pousr]|github_pat|xox[baprs]|glpat|AIza|hf|npm|pypi|ibssh|huli)_[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bsk-[A-Za-z0-9_-]{8,}\\b"),
        Regex("\\bAKIA[A-Z0-9]{16}\\b"),
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\b"),
        Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----")
    )

    /** 附带字段脱敏：明确令牌形态掩码 + URL 凭据剥离；普通名称/路径原样。 */
    internal fun redactIncidentalSecrets(text: String): String {
        var out = stripUrlSecrets(text)
        for (pattern in INCIDENTAL_SECRET_PATTERNS) {
            out = pattern.replace(out, "••••")
        }
        return out
    }

    private fun String?.redactedIncidental(): String? = this?.let(::redactIncidentalSecrets)

    /**
     * 明文备份的 metadata 全量脱敏：配置文件正文（LogRedactor）之外，
     * 多类设置的附带字符串字段（供应商/连接/挂载/插件/模型参数/同步/
     * 推送/代理/容器 profile/应用设置 id 与模型名/凭证附带字段/授权
     * 规则 pattern）同样可能嵌令牌，一并掩码。已知秘密字段（apiKey、
     * 密码、webhook、env 值等）不在此掩码——由 [plaintextSecretsPresent]
     * 复扫命中后拒绝明文导出/导入，不能靠脱敏悄悄放行。
     */
    fun redactConfigFilesForPlaintext(meta: BackupMetadata): BackupMetadata {
        val redact = com.hulicode.core.util.LogRedactor::redactInlineSecrets
        val incidental = ::redactIncidentalSecrets
        return meta.copy(
            skills = meta.skills.map {
                it.copy(path = incidental(it.path), content = redact(it.content))
            },
            promptFiles = meta.promptFiles.map {
                it.copy(path = incidental(it.path), content = redact(it.content))
            },
            agentDefinitions = meta.agentDefinitions.map {
                it.copy(path = incidental(it.path), content = redact(it.content))
            },
            memoryFiles = meta.memoryFiles.map {
                it.copy(path = incidental(it.path), content = redact(it.content))
            },
            providers = meta.providers.map {
                it.copy(
                    name = incidental(it.name),
                    baseUrl = incidental(it.baseUrl),
                    defaultModel = incidental(it.defaultModel),
                    models = incidental(it.models),
                    selectedModel = incidental(it.selectedModel),
                    dashboardScriptPath = it.dashboardScriptPath.redactedIncidental(),
                    proxyHost = it.proxyHost.redactedIncidental(),
                    proxyUsername = it.proxyUsername.redactedIncidental(),
                    vendorProfileId = it.vendorProfileId.redactedIncidental()
                )
            },
            remoteConnections = meta.remoteConnections.map {
                it.copy(
                    name = incidental(it.name),
                    host = incidental(it.host),
                    username = incidental(it.username)
                )
            },
            remoteMounts = meta.remoteMounts.map {
                it.copy(
                    remotePath = incidental(it.remotePath),
                    localMountPath = incidental(it.localMountPath)
                )
            },
            globalPermissionRules = meta.globalPermissionRules.map {
                it.copy(pattern = incidental(it.pattern))
            },
            plugins = meta.plugins.map {
                it.copy(
                    sourceName = it.sourceName.redactedIncidental(),
                    indexUrl = it.indexUrl.redactedIncidental(),
                    repository = it.repository.redactedIncidental(),
                    devDirName = it.devDirName.redactedIncidental()
                )
            },
            modelParameters = meta.modelParameters.map {
                it.copy(
                    key = incidental(it.key),
                    id = incidental(it.id),
                    displayName = incidental(it.displayName)
                )
            },
            modelReasoningEfforts = meta.modelReasoningEfforts.map {
                it.copy(key = incidental(it.key))
            },
            subagentTiers = meta.subagentTiers.map {
                it.copy(
                    providerId = incidental(it.providerId),
                    model = incidental(it.model)
                )
            },
            disabledSkills = meta.disabledSkills.map(incidental),
            workspaces = meta.workspaces.map { it.copy(name = incidental(it.name)) },
            syncSettings = meta.syncSettings?.copy(
                ignoredPatterns = incidental(meta.syncSettings.ignoredPatterns)
            ),
            pushNotification = meta.pushNotification?.copy(
                smtpHost = incidental(meta.pushNotification.smtpHost),
                smtpUsername = incidental(meta.pushNotification.smtpUsername),
                smtpFrom = incidental(meta.pushNotification.smtpFrom),
                smtpTo = incidental(meta.pushNotification.smtpTo)
            ),
            proxyConfig = meta.proxyConfig?.copy(
                host = incidental(meta.proxyConfig.host),
                username = incidental(meta.proxyConfig.username),
                noProxy = incidental(meta.proxyConfig.noProxy)
            ),
            containerConfig = meta.containerConfig?.copy(
                customProfiles = meta.containerConfig.customProfiles.map { profile ->
                    profile.copy(
                        name = incidental(profile.name),
                        shellPath = profile.shellPath.redactedIncidental(),
                        extraBindings = profile.extraBindings.map(incidental),
                        rootfsSource = when (val source = profile.rootfsSource) {
                            is com.hulicode.feature.execution.domain.RootfsSource.Asset ->
                                source.copy(path = incidental(source.path))
                            is com.hulicode.feature.execution.domain.RootfsSource.LocalFile ->
                                source.copy(uri = incidental(source.uri))
                            is com.hulicode.feature.execution.domain.RootfsSource.RemoteSsh ->
                                source.copy(
                                    remoteWorkspacePath = incidental(source.remoteWorkspacePath)
                                )
                        }
                    )
                }
            ),
            gitCredentials = meta.gitCredentials.map {
                it.copy(
                    host = incidental(it.host),
                    username = incidental(it.username),
                    email = incidental(it.email)
                )
            },
            genericCredentials = meta.genericCredentials.map {
                it.copy(
                    name = incidental(it.name),
                    server = incidental(it.server),
                    username = incidental(it.username),
                    note = redact(it.note)
                )
            },
            visionProviderId = incidental(meta.visionProviderId),
            visionModel = incidental(meta.visionModel),
            compactionProviderId = incidental(meta.compactionProviderId),
            compactionModel = incidental(meta.compactionModel),
            defaultProviderId = incidental(meta.defaultProviderId),
            defaultModel = incidental(meta.defaultModel),
            titleProviderId = incidental(meta.titleProviderId),
            titleModel = incidental(meta.titleModel),
            imageGenProviderId = incidental(meta.imageGenProviderId),
            imageGenModel = incidental(meta.imageGenModel),
            activeBackendId = meta.activeBackendId.redactedIncidental(),
            // 新增段附带字段：备份目标名称/路径/账号/桶、SSH 索引、
            // IM config/bindings 内嵌凭据（externalId 可能是带 key 的
            // Webhook URL、label/title 可能粘贴令牌）一并脱敏/剥离。
            backupTargets = meta.backupTargets.map {
                it.copy(
                    name = incidental(it.name),
                    endpoint = incidental(it.endpoint),
                    basePath = incidental(it.basePath),
                    username = incidental(it.username),
                    bucket = incidental(it.bucket),
                    region = incidental(it.region)
                )
            },
            imBridge = meta.imBridge?.copy(
                configJson = stripImBridgeJsonSecrets(meta.imBridge.configJson),
                bindingsJson = stripImBridgeJsonSecrets(meta.imBridge.bindingsJson)
            ),
            sshHostKeys = meta.sshHostKeys.entries.associate {
                incidental(it.key) to incidental(it.value)
            },
            sshLoginKeys = meta.sshLoginKeys.map {
                it.copy(
                    id = incidental(it.id),
                    name = incidental(it.name),
                    fingerprint = it.fingerprint.redactedIncidental(),
                    fileName = incidental(it.fileName)
                )
            },
            autoBackup = meta.autoBackup?.copy(
                frequency = incidental(meta.autoBackup.frequency)
            ),
            navBarStyle = meta.navBarStyle.redactedIncidental(),
            extraGeneralSettings = meta.extraGeneralSettings?.copy(
                runMessageDeliveryMode =
                    meta.extraGeneralSettings.runMessageDeliveryMode.redactedIncidental()
            ),
            customFontName = meta.customFontName.redactedIncidental()
        )
    }

    /**
     * IM 桥接 config/bindings JSON 的凭据剥离（明文/不含密钥导出）：
     * 递归遍历，凭据类键名（token/secret/password/credential/webhook
     * 等）的值清空，其余字符串做附带字段脱敏（URL 凭据剥离 + 明确
     * 令牌形态掩码，如 externalId 里的企业微信 Webhook URL 的 key
     * 查询参数）。解析失败 fail-closed 返回空串，绝不原样带出无法
     * 审查的 JSON。secrets 段不在此处理（已知秘密字段由
     * [plaintextSecretsPresent] 复扫拒绝）。
     */
    fun stripImBridgeJsonSecrets(raw: String): String {
        if (raw.isBlank()) return raw
        val parsed = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw)
        }.getOrNull() ?: return ""
        return stripJsonSecrets(parsed).toString()
    }

    /** IM JSON 是否仍带凭据（畸形 JSON 按带凭据论，fail-closed）。 */
    internal fun imBridgeJsonSecretsPresent(raw: String): Boolean {
        if (raw.isBlank()) return false
        val parsed = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw)
        }.getOrNull() ?: return true
        return stripJsonSecrets(parsed).toString() != parsed.toString()
    }

    private fun stripJsonSecrets(
        element: kotlinx.serialization.json.JsonElement
    ): kotlinx.serialization.json.JsonElement = when (element) {
        is kotlinx.serialization.json.JsonObject ->
            kotlinx.serialization.json.JsonObject(
                element.entries.associate { (key, value) ->
                    key to if (isImSecretKeyName(key)) {
                        when (value) {
                            is kotlinx.serialization.json.JsonArray ->
                                kotlinx.serialization.json.JsonArray(emptyList())
                            is kotlinx.serialization.json.JsonObject ->
                                kotlinx.serialization.json.JsonObject(emptyMap())
                            is kotlinx.serialization.json.JsonNull -> value
                            else -> kotlinx.serialization.json.JsonPrimitive("")
                        }
                    } else {
                        stripJsonSecrets(value)
                    }
                }
            )
        is kotlinx.serialization.json.JsonArray ->
            kotlinx.serialization.json.JsonArray(element.map { stripJsonSecrets(it) })
        is kotlinx.serialization.json.JsonPrimitive ->
            if (element.isString) {
                kotlinx.serialization.json.JsonPrimitive(
                    redactIncidentalSecrets(element.content)
                )
            } else {
                element
            }
        else -> element
    }

    /**
     * IM JSON 凭据类键名（窄口径，避免误伤 sessionId/ownerId 等
     * 标识字段）：归一化后等于/以 token、secret、password、
     * credential 结尾，或含 apikey/accesskey/privatekey/webhook。
     */
    private fun isImSecretKeyName(rawKey: String): Boolean {
        val key = rawKey.lowercase().filter { it.isLetterOrDigit() }
        if (key.isEmpty()) return false
        if (key in setOf(
                "key", "keys", "auth", "authorization", "cookie",
                "pwd", "passwd", "passphrase", "sessiontoken"
            )
        ) return true
        return key.endsWith("token") || key.endsWith("secret") ||
            key.endsWith("password") || key.endsWith("credential") ||
            key.contains("apikey") || key.contains("accesskey") ||
            key.contains("privatekey") || key.contains("webhook")
    }

    fun plaintextSecretsPresent(meta: BackupMetadata): Boolean {
        if (meta.gitCredentials.any {
                it.token.isNotBlank() || it.sshPrivateKey.isNotBlank() || it.oauthRefreshToken.isNotBlank()
            }
        ) return true
        if (meta.genericCredentials.any { it.secret.isNotBlank() }) return true
        if (meta.providers.any {
                it.apiKey.isNotBlank() || !it.apiKeys.isNullOrBlank() || !it.scriptParams.isNullOrBlank() ||
                    !it.customHeaders.isNullOrBlank() || !it.proxyPassword.isNullOrBlank() ||
                    // baseUrl 的 userinfo/查询/片段令牌同样是密钥，明文备份不得携带。
                    stripUrlSecrets(it.baseUrl) != it.baseUrl
            }
        ) return true
        if (meta.plugins.any { plugin ->
                listOf(plugin.indexUrl, plugin.repository).any {
                    !it.isNullOrBlank() && stripUrlSecrets(it) != it
                }
            }
        ) return true
        if (meta.remoteConnections.any {
                it.authData.isNotBlank() || !it.passphrase.isNullOrBlank() ||
                    it.username.startsWith("ibssh_")
            }
        ) return true
        // 配置文件内容（记忆/技能/提示词/子代理定义）里内嵌的令牌同样算密钥：
        // 明文导出先经 redactConfigFilesForPlaintext 脱敏，这里复扫兜底；
        // 明文导入命中则拒绝（旧包/手工构造包）。工作区代码文件不在此列
        // （用户代码自行负责，且导出界面已提示明文风险）。
        val configContents = meta.memoryFiles.map { it.content } +
            meta.skills.map { it.content } + meta.promptFiles.map { it.content } +
            meta.agentDefinitions.map { it.content }
        if (configContents.any { content ->
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(content) != content
            }
        ) return true
        if (!meta.proxyConfig?.password.isNullOrBlank()) return true
        if (meta.backupTargets.any {
                it.password.isNotBlank() || it.accessKey.isNotBlank() || it.secretKey.isNotBlank() ||
                    stripUrlSecrets(it.endpoint) != it.endpoint
            }
        ) return true
        if (meta.imBridge?.secrets?.values?.any { it.isNotBlank() } == true) return true
        // IM config/bindings 内嵌凭据（Webhook URL 的 key、凭据类键值、
        // label/title 里的令牌）同样算密钥；畸形 JSON fail-closed。
        if (meta.imBridge != null &&
            (imBridgeJsonSecretsPresent(meta.imBridge.configJson) ||
                imBridgeJsonSecretsPresent(meta.imBridge.bindingsJson))
        ) return true
        if (meta.sshLoginKeys.any { !it.passphrase.isNullOrBlank() }) return true
        if (!meta.autoBackup?.password.isNullOrBlank()) return true
        if (meta.mcpServers.any { mcpSecretsPresent(it) }) return true
        if (meta.containerConfig?.customProfiles.orEmpty().any { profile ->
                profile.env.values.any { it.isNotBlank() } ||
                    stripMcpArgs(profile.extraArgs) != profile.extraArgs
            }
        ) return true
        val push = meta.pushNotification
        if (push != null && (!push.smtpPassword.isNullOrBlank() || push.webhookUrl.isNotBlank())) return true
        // 附带字符串字段（名称/路径/主机/模型名/绑定/rootfs/凭证 note 等）
        // 嵌明确令牌形态同样算密钥：此前只扫已知秘密字段，把令牌塞进
        // dashboardScriptPath、extraBindings、generic note、mount 路径等
        // 即可绕过明文扫描。明文导出先脱敏再复扫，导入命中直接拒绝。
        val incidentalFields = buildList {
            meta.providers.forEach {
                add(it.name); add(it.defaultModel); add(it.models); add(it.selectedModel)
                it.dashboardScriptPath?.let(::add); it.proxyHost?.let(::add)
                it.proxyUsername?.let(::add); it.vendorProfileId?.let(::add)
            }
            meta.remoteConnections.forEach { add(it.name); add(it.host); add(it.username) }
            meta.remoteMounts.forEach { add(it.remotePath); add(it.localMountPath) }
            meta.globalPermissionRules.forEach { add(it.pattern) }
            meta.plugins.forEach {
                it.sourceName?.let(::add); it.devDirName?.let(::add)
            }
            meta.modelParameters.forEach { add(it.key); add(it.id); add(it.displayName) }
            meta.modelReasoningEfforts.forEach { add(it.key) }
            meta.subagentTiers.forEach { add(it.providerId); add(it.model) }
            addAll(meta.disabledSkills)
            meta.workspaces.forEach { add(it.name) }
            meta.syncSettings?.let { add(it.ignoredPatterns) }
            push?.let {
                add(it.smtpHost); add(it.smtpUsername); add(it.smtpFrom); add(it.smtpTo)
            }
            meta.proxyConfig?.let { add(it.host); add(it.username); add(it.noProxy) }
            meta.containerConfig?.customProfiles.orEmpty().forEach { profile ->
                add(profile.name)
                profile.shellPath?.let(::add)
                addAll(profile.extraBindings)
                when (val source = profile.rootfsSource) {
                    is com.hulicode.feature.execution.domain.RootfsSource.Asset ->
                        add(source.path)
                    is com.hulicode.feature.execution.domain.RootfsSource.LocalFile ->
                        add(source.uri)
                    is com.hulicode.feature.execution.domain.RootfsSource.RemoteSsh ->
                        add(source.remoteWorkspacePath)
                }
            }
            meta.gitCredentials.forEach { add(it.host); add(it.username); add(it.email) }
            meta.genericCredentials.forEach {
                add(it.name); add(it.server); add(it.username)
                // note 是自由文本，按正文口径全量扫描。
                if (com.hulicode.core.util.LogRedactor.redactInlineSecrets(it.note) != it.note) {
                    return true
                }
            }
            add(meta.visionProviderId); add(meta.visionModel)
            add(meta.compactionProviderId); add(meta.compactionModel)
            add(meta.defaultProviderId); add(meta.defaultModel)
            add(meta.titleProviderId); add(meta.titleModel)
            add(meta.imageGenProviderId); add(meta.imageGenModel)
            meta.activeBackendId?.let(::add)
            meta.skills.forEach { add(it.path) }
            meta.promptFiles.forEach { add(it.path) }
            meta.agentDefinitions.forEach { add(it.path) }
            meta.memoryFiles.forEach { add(it.path) }
            // 新增段附带字段与 redactConfigFilesForPlaintext 同口径复扫。
            meta.backupTargets.forEach {
                add(it.name); add(it.endpoint); add(it.basePath)
                add(it.username); add(it.bucket); add(it.region)
            }
            meta.sshHostKeys.forEach { (key, value) -> add(key); add(value) }
            meta.sshLoginKeys.forEach {
                add(it.id); add(it.name); add(it.fileName)
                it.fingerprint?.let(::add)
            }
            meta.autoBackup?.let { add(it.frequency) }
            meta.navBarStyle?.let(::add)
            meta.extraGeneralSettings?.runMessageDeliveryMode?.let(::add)
            meta.customFontName?.let(::add)
        }
        if (incidentalFields.any { redactIncidentalSecrets(it) != it }) return true
        return false
    }

    /** 密钥类键名（MCP args 的 --token=… / TOKEN=…、URL 查询参数等）。 */
    private val SECRET_KEY_REGEX = Regex(
        "(?i)(token|secret|pass(word|wd)?|pwd|api[-_]?key|access[-_]?key|auth|credential|private[-_]?key|cookie|session)"
    )

    /**
     * 键名是否密钥类：除 [SECRET_KEY_REGEX] 外，裸 `key` / `keys` 分段也算
     * （`--key 值` 是常见漏口），但按分段匹配避免误伤 monkey/keyboard 等普通词。
     */
    internal fun isSecretKeyName(rawKey: String): Boolean {
        val key = rawKey.trim().trimStart('-')
        if (key.isEmpty()) return false
        if (SECRET_KEY_REGEX.containsMatchIn(key)) return true
        val segments = key.split(Regex("[-_./]")).filter { it.isNotEmpty() }
        return segments.any { it.equals("key", true) || it.equals("keys", true) }
    }

    /** HTTP 头名是否携带密钥（Authorization/Cookie/X-Api-Key 等）。 */
    private fun isSecretHeaderName(name: String): Boolean {
        val normalized = name.trim().lowercase()
        return normalized == "authorization" || normalized == "cookie" ||
            normalized == "set-cookie" || normalized == "x-auth-token" ||
            isSecretKeyName(normalized)
    }

    /**
     * MCP 配置是否实际携带密钥：env/headers 值、args/command 中的令牌、
     * url/authServer 的 userinfo/查询令牌。auth.clientId 是 OAuth 公开标识、
     * 不算密钥（明文导入不因此拒绝），但导出剥离时仍一并去掉，见 [stripMcpSecrets]。
     */
    fun mcpSecretsPresent(server: McpServerConfig): Boolean =
        server.env.values.any { it.isNotBlank() } ||
            server.headers.values.any { it.isNotBlank() } ||
            stripMcpArgs(server.args) != server.args ||
            (server.command != null && stripMcpCommand(server.command) != server.command) ||
            (server.url != null && stripUrlSecrets(server.url) != server.url) ||
            (server.auth?.authServer != null &&
                stripUrlSecrets(server.auth.authServer) != server.auth.authServer)

    /**
     * 未勾选「包含密钥」导出时剥离 MCP 密钥（保留键名/参数名便于用户回填）：
     * env/headers 的值、args 里 --token 值 / --token=值 / TOKEN=值 / Bearer 令牌、
     * url 的 userinfo 与密钥类查询参数。只剥 env/headers 会让 args 里的令牌明文进备份。
     */
    fun stripMcpSecrets(servers: List<McpServerConfig>): List<McpServerConfig> =
        servers.map { server ->
            server.copy(
                env = server.env.mapValues { "" },
                headers = server.headers.mapValues { "" },
                args = stripMcpArgs(server.args),
                // command 可能是整条 shell 命令（`TOKEN=… npx … --token …`），
                // 只剥 args/env 会让它原样进明文/自动备份。
                command = server.command?.let { stripMcpCommand(it) },
                url = server.url?.let { stripUrlSecrets(it) },
                // auth 的 clientId/authServer 不进明文备份（authServer 可能带
                // userinfo/查询令牌，也暴露内网授权服务器）；保留 type/scopes 便于回填。
                auth = server.auth?.copy(clientId = null, authServer = null)
            )
        }

    /** 剥离 command 字符串内嵌的密钥（env 赋值、--flag 值、头行、Bearer、URL 令牌）。 */
    fun stripMcpCommand(command: String): String = stripInlineSecrets(command)

    /**
     * 剥离 args 中的密钥值；普通参数原样保留。覆盖形态：
     * `--token 值` / `--key 值` / `--token=值` / `TOKEN=值`、
     * `--header "Authorization: Bearer …"` / `-H "X-Api-Key: …"` / 裸头行、
     * 任意位置的 `Bearer …` / `Basic …`、URL 的 userinfo/查询/片段令牌。
     */
    fun stripMcpArgs(args: List<String>): List<String> {
        val result = ArrayList<String>(args.size)
        var stripNext = false
        var stripNextHeader = false
        for (arg in args) {
            when {
                stripNext -> {
                    result += ""
                    stripNext = false
                }
                stripNextHeader -> {
                    result += stripHeaderValue(arg)
                    stripNextHeader = false
                }
                else -> {
                    val eq = arg.indexOf('=')
                    val key = if (eq > 0) arg.substring(0, eq) else null
                    val flag = arg.trimStart('-')
                    when {
                        // --header=Authorization: Bearer … / --header="X-Api-Key: …"
                        key != null && (key.trimStart('-').equals("header", true) ||
                            key.equals("-H", true)) ->
                            result += arg.substring(0, eq + 1) + stripHeaderValue(arg.substring(eq + 1))
                        // --token=值 / --key=值 / TOKEN=值：保留键名，清空值。
                        key != null && isSecretKeyName(key) &&
                            arg.substring(eq + 1).isNotEmpty() ->
                            result += arg.substring(0, eq + 1)
                        // --header 值 / -H 值：下一项是头行，按头名决定是否剥值。
                        eq < 0 && (flag.equals("header", true) || arg == "-H") -> {
                            result += arg
                            stripNextHeader = true
                        }
                        // --token 值 / --key 值：下一项是密钥值。
                        eq < 0 && arg.startsWith("-") && isSecretKeyName(flag) -> {
                            result += arg
                            stripNext = true
                        }
                        else -> result += stripInlineSecrets(arg)
                    }
                }
            }
        }
        return result
    }

    /** 剥离单个参数内嵌的密钥：裸 HTTP 头行、Bearer/Basic 令牌、URL 密钥。 */
    private fun stripInlineSecrets(arg: String): String {
        // 裸头行 `Authorization: Bearer …` / `X-Api-Key: …`（无 --header 前缀）。
        val header = Regex("^([A-Za-z][A-Za-z0-9-]{0,63})\\s*:\\s*(\\S.*)$").matchEntire(arg)
        if (header != null && isSecretHeaderName(header.groupValues[1]) &&
            !arg.contains("://")
        ) {
            return "${header.groupValues[1]}: "
        }
        var result = arg.replace(Regex("(?i)\\b(bearer|basic)\\s+\\S+")) { match ->
            val scheme = match.groupValues[1].lowercase()
                .replaceFirstChar { it.uppercase() }
            "$scheme "
        }
        // 整条命令形态的内嵌密钥：`TOKEN=… npx …`、`--token 值`（空格分隔）、
        // `-H "X-Api-Key: …"`。此前只认单个 arg 恰为 --token=值 / TOKEN=值，
        // command 字段与拼成一串的 args 都会漏。
        result = result.replace(
            Regex("(?i)(--(?:api[-_]?key|access[-_]?key|access[-_]?token|token|secret|password|passwd|pwd|auth|credential|private[-_]?key|cookie|session|key)(?:[-_][\\w]+)?\\s+)\\S+")
        ) { it.groupValues[1] }
        result = result.replace(Regex("([A-Za-z_][A-Za-z0-9_-]*)=([^\\s\"'&;,)\\]}]+)")) { match ->
            if (isSecretKeyName(match.groupValues[1])) "${match.groupValues[1]}=" else match.value
        }
        result = result.replace(
            Regex("(?i)((?:authorization|cookie|set-cookie|x-api-key|x-auth-token|private-token)\\s*:\\s*)\\S+")
        ) { it.groupValues[1] }
        result = stripUrlSecrets(result)
        return result
    }

    /** `--header` 的值：密钥类头只保留头名；非密钥头仍剥内嵌 Bearer/URL 令牌。 */
    private fun stripHeaderValue(value: String): String {
        val colon = value.indexOf(':')
        if (colon > 0 && isSecretHeaderName(value.substring(0, colon))) {
            return value.substring(0, colon + 1) + " "
        }
        return stripInlineSecrets(value)
    }

    /**
     * 剥离 URL 的 userinfo、密钥类查询参数与片段参数值；非 URL 字符串原样返回。
     * 片段既可能是 `#access_token=…&…` 参数串，也可能是裸令牌——含 `=` 的按
     * 参数逐个剥，密钥类键名开头的整段清空；普通锚点（`#section`）保留。
     */
    fun stripUrlSecrets(value: String): String {
        if (!value.contains("://")) return value
        var result = value.replace(Regex("^(\\w[\\w+.-]*://)[^/@\\s]+@"), "$1")
        result = result.replace(Regex("([?&][^=&#\\s]+)=([^&#\\s]*)")) { match ->
            val key = match.groupValues[1].substring(1)
            if (isSecretKeyName(key) && match.groupValues[2].isNotEmpty()) {
                "${match.groupValues[1]}="
            } else {
                match.value
            }
        }
        val hash = result.indexOf('#')
        if (hash >= 0 && hash < result.length - 1) {
            val fragment = result.substring(hash + 1)
            val strippedFragment = when {
                fragment.contains('=') -> fragment.split('&').joinToString("&") { part ->
                    val eq = part.indexOf('=')
                    if (eq > 0 && isSecretKeyName(part.substring(0, eq)) &&
                        part.substring(eq + 1).isNotEmpty()
                    ) {
                        part.substring(0, eq + 1)
                    } else {
                        part
                    }
                }
                // 裸片段以密钥类词开头（如 #token-abc123）整段清空。
                isSecretKeyName(fragment.substringBefore('-').substringBefore('_')) -> ""
                else -> fragment
            }
            result = result.substring(0, hash + 1) + strippedFragment
        }
        return result
    }

    /** 未勾选「包含密钥」导出时剥离容器 profile 的 env 值与额外参数令牌（保留键名便于回填）。 */
    fun stripContainerSecrets(config: ContainerConfigDto): ContainerConfigDto =
        config.copy(
            customProfiles = config.customProfiles.map { profile ->
                profile.copy(
                    env = profile.env.mapValues { "" },
                    extraArgs = stripMcpArgs(profile.extraArgs)
                )
            }
        )

    /**
     * 还原的容器 profile 能否继承本地同 id profile 的 env 秘密：
     * 同 id 不是身份证明——恶意备份可复用本地 id、改 extraBindings/
     * extraArgs/rootfs 后借继承把本地 env 令牌注入它控制的容器。
     * 仅当除 env 外全部字段与本地完全一致（同一 profile 的剥离版
     * 备份）时才允许继承，否则 env 保持剥离的空值待用户回填。
     */
    fun canInheritProfileEnv(
        existing: com.hulicode.feature.execution.domain.ContainerProfile,
        incoming: com.hulicode.feature.execution.domain.ContainerProfile
    ): Boolean =
        existing.id == incoming.id &&
            existing.copy(env = incoming.env) == incoming

    /**
     * 工作区相对路径按文件名/路径判定是否为秘密文件（不看内容、大小）：
     * 明文/自动备份扫描时大文件与二进制无法靠内容扫描兜底，必须按名
     * 拦截。此前只认 .env/.pem/.key/id_rsa/id_ed25519/credentials.json，
     * .npmrc、.aws/credentials、id_ecdsa、.p12/.pfx、kubeconfig 等
     * 全部可绕过。公钥（.pub）与示例文件（.example/.sample/.template）
     * 不算秘密。
     */
    fun isSensitiveWorkspacePath(parts: List<String>): Boolean {
        if (parts.isEmpty()) return false
        val lower = parts.map { it.lowercase() }
        val name = lower.last()
        if (name.endsWith(".pub")) return false
        val parent = lower.getOrNull(lower.size - 2)
        // 目录级：.ssh/.gnupg/.aws/.azure/.kube 下文件默认按秘密处理。
        if (lower.any { it in setOf(".ssh", ".gnupg", ".aws", ".azure", ".kube") }) {
            return true
        }
        if (parent == ".docker" && name == "config.json") return true
        if (parent == ".cargo" && (name == "credentials" || name == "credentials.toml")) return true
        if (parent == ".gem" && name == "credentials") return true
        if (parent == "gh" && name == "hosts.yml") return true
        if (lower.windowed(2).any { it == listOf(".config", "gcloud") }) return true
        val exampleSuffixes = listOf(".example", ".sample", ".template", ".dist")
        if (name == ".env" ||
            (name.startsWith(".env.") && exampleSuffixes.none { name.endsWith(it) })
        ) return true
        val sensitiveNames = setOf(
            ".npmrc", ".yarnrc", ".yarnrc.yml", ".pnpmrc", ".netrc",
            ".git-credentials", ".dockercfg", ".terraformrc", ".vault-token",
            ".my.cnf", ".pgpass", ".s3cfg", ".boto", ".pypirc",
            "kubeconfig", "credentials", "auth.json",
            "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519",
            "id_ecdsa_sk", "id_ed25519_sk", "identity",
            "key.properties", "signing.properties", "keystore.properties",
            ".credentials", "service-account.json", "service_account.json"
        )
        if (name in sensitiveNames) return true
        if (name.endsWith(".kubeconfig")) return true
        if ((name.startsWith("credentials.") || name.startsWith("credential.")) &&
            name.substringAfterLast('.') in setOf("json", "xml", "yaml", "yml", "toml", "ini")
        ) return true
        if (name.startsWith("service-account") && name.endsWith(".json")) return true
        val sensitiveExtensions = setOf(
            "pem", "key", "p12", "pfx", "pkcs12", "jks", "keystore",
            "kdbx", "ppk", "ovpn"
        )
        if (name.substringAfterLast('.', "") in sensitiveExtensions) return true
        return false
    }

    /**
     * 工作区相对路径是否为 `.git/hooks` 下文件（任意层级仓库）：
     * hooks 在 git 操作时自动执行，备份导出不带、还原不写，
     * 否则恶意备份/明文备份可借 hooks 在还原后执行任意命令。
     * 子模块名可含斜杠（`libs/foo` 的 gitdir 是
     * `.git/modules/libs/foo/`），此前只认 `modules/<单段名>/hooks`，
     * 含斜杠子模块的 hooks 不认、原样还原。现按「modules/worktrees
     * 之下任意层级出现 hooks 段」判定；子模块名恰含 hooks 段时
     * 其 gitdir 文件会被误排除，属 fail-safe 方向。
     */
    fun isGitHooksPath(parts: List<String>): Boolean {
        val gitIndex = parts.indexOf(".git")
        if (gitIndex < 0) return false
        val rel = parts.drop(gitIndex + 1)
        if (rel.firstOrNull() == "hooks") return true
        return rel.firstOrNull() in setOf("modules", "worktrees") &&
            rel.drop(1).contains("hooks")
    }

    /**
     * 工作区相对路径是否为 git 配置文件：`.git/config`、
     * `.git/config.worktree`、子模块 `.git/modules/<name>/config`
     * （含嵌套子模块与含斜杠的子模块名 `libs/foo`，此前按
     * `modules/<单段名>` 成对匹配，含斜杠时不认、命令键不净化
     * 直接落盘）、worktree 专属
     * `.git/worktrees/<name>/config.worktree`（及子模块下的
     * worktree）。`.gitmodules` 同为 git config 格式且含
     * submodule url/update（ext:: 传输与 !命令），一并净化。
     */
    fun isGitConfigPath(parts: List<String>): Boolean {
        val name = parts.lastOrNull() ?: return false
        if (name == ".gitmodules") return true
        if (name != "config" && name != "config.worktree") return false
        val gitIndex = parts.indexOf(".git")
        if (gitIndex < 0) return false
        val rel = parts.drop(gitIndex + 1).dropLast(1)
        return when {
            rel.isEmpty() -> true
            // modules 之下任意层级（含斜杠子模块名/嵌套子模块）gitdir。
            rel.firstOrNull() == "modules" -> true
            // worktrees/<name>（子模块下的 worktree 已由 modules 覆盖）。
            rel.size >= 2 && rel[rel.size - 2] == "worktrees" -> true
            else -> false
        }
    }

    /**
     * 指向工作区外的 git 指针文件：`.git` gitdir 指针、`.git/commondir`、
     * `.git/worktrees/<name>/gitdir` 与 `commondir`、子模块 gitdir
     * （含含斜杠子模块名）下的 `commondir`/`gitdir`、对象库
     * alternates（可让 git 读外部对象库，含嵌套子模块）。
     * 导出不带、还原不写。
     */
    fun isGitDirPointerPath(parts: List<String>): Boolean {
        if (parts.lastOrNull() == ".git") return true
        val gitIndex = parts.indexOf(".git")
        if (gitIndex < 0) return false
        val rel = parts.drop(gitIndex + 1)
        return rel.lastOrNull() == "commondir" ||
            rel.takeLast(3) == listOf("objects", "info", "alternates") ||
            (rel.lastOrNull() == "gitdir" &&
                rel.firstOrNull() in setOf("modules", "worktrees"))
    }

    /**
     * 工作区相对路径是否为 git 历史对象（任意层级仓库的 `.git/objects/` 下，
     * 含 pack 与子模块 objects，子模块名可含斜杠）：历史里可能有
     * 已删除文件中的密钥，loose 对象是 zlib 压缩、pack 是 delta
     * 编码，逐字节内容扫描证明不了无密钥。明文备份遇到 git 历史
     * 一律拒绝（要求设口令加密），加密备份不受影响。
     */
    fun isGitHistoryPath(parts: List<String>): Boolean {
        for (i in parts.indices) {
            if (parts[i] != ".git") continue
            val rel = parts.drop(i + 1)
            if (rel.firstOrNull() == "objects" && rel.size > 1) return true
            // 子模块 gitdir：.git/modules/<含斜杠名>/objects/**
            if (rel.firstOrNull() == "modules" &&
                rel.indices.any {
                    rel[it] == "objects" && it > 1 && rel.size > it + 1
                }
            ) return true
        }
        return false
    }

    private val BARE_SECRET_PATTERNS = listOf(
        // 中文/口语形态的裸密码：密码：xxx、口令是 xxx、password is xxx；
        // 含「登录密码/账号密码」前缀、全角空格、引号包裹与无连接词形态
        // （密码 abc123 / 密码：【abc】），此前只认 是/为/:/：/= 连接。
        Regex("(?i)(?:登录密码|账号密码|账户密码|密码|口令|密钥|令牌|password|passwd|pwd|secret|token)(?:[\\s\\u3000]*(?:是|为|:|：|=)[\\s\\u3000]*|[\\s\\u3000]+)[「【\"'‘“]?\\S{4,}"),
        // 连接串形态：scheme://user:pass@host（LogRedactor 只覆盖 http/https）。
        Regex("(?i)\\b(?:postgres(?:ql)?|mysql|mongodb(?:\\+srv)?|redis|amqp|ftp|ssh)://[^\\s/@:]+:[^\\s/@]+@"),
        // AWS secret access key 形态：40 字符 base64 且邻近 aws 关键词。
        Regex("(?i)aws[^\\n]{0,40}[A-Za-z0-9/+=]{40}(?![A-Za-z0-9/+=])"),
        // 私钥头（无完整 PEM 块时 LogRedactor 的整块正则不命中）。
        Regex("-----BEGIN (?:[A-Z ]+ )?PRIVATE KEY-----")
    )

    /**
     * 文本是否含明文秘密：已知令牌形态（LogRedactor）+ 裸密码启发式。
     * 裸高熵/无上下文的短密码在原理上无法可靠识别，残留靠明文备份
     * 本身要求可信位置兜底；这里堵住可识别的常见形态。
     */
    fun containsPlaintextSecret(text: String): Boolean {
        // UTF-16LE/BE 文本按 ISO-8859-1 读入时 ASCII 字符间夹 NUL，
        // 去 NUL 后再扫一遍（中文 UTF-16 由扫描器按 UTF-16 解码兜底，
        // 见 PlaintextSecretScanner）。
        val normalized = if ('\u0000' in text) text.replace("\u0000", "") else text
        return com.hulicode.core.util.LogRedactor.redactInlineSecrets(normalized) != normalized ||
            BARE_SECRET_PATTERNS.any { it.containsMatchIn(normalized) }
    }

    /**
     * 净化 `.git/config`（含 `config.worktree`、子模块 config）：远程
     * URL 的 userinfo/令牌剥离（明文与自动备份不得带 token），可执行
     * 命令/重定向的键整段丢弃——credential/include/url/protocol/alias/
     * pager/difftool/mergetool 整段，filter 段只留已知安全 git-lfs 值，
     * 其余段按段丢危险键（core.hooksPath/fsmonitor/sshCommand/worktree、
     * http.proxy/extraHeader/cookieFile/ssl*、remote.*.proxy/vcs/
     * uploadPack/receivePack、branch.*.mergeoptions、pull.twohead、
     * gpg.*.program/defaultKeyCommand、interactive.diffFilter、
     * submodule.*.update=!命令、log.showSignature 等）。
     * 段头认废弃语法 `[remote.origin]`/`[filter.evil]`（段名取
     * 首个点之前，此前整串当段名导致按段危险键与 filter 判定
     * 全部落空）；值按 git 语义去引号后判定（`update="!evil"`
     * 此前不以 ! 开头被保留）；`ext::`/`fd::` 等远程助手传输
     * URL（`<scheme>::<command>`，fetch 时执行命令）整行丢弃。
     * 保留 remote/branch/user 等无害配置，仓库还原后仍可直接使用，
     * 只是远程地址不带凭据、需经凭据系统重新鉴权。
     * 被丢键的续行（行尾 `\`）一并丢弃，防续行残留拼成新键注入。
     */
    fun sanitizeGitConfig(content: String): String {
        val droppedSections = setOf(
            "credential", "include", "includeif", "url", "protocol",
            "alias", "pager", "difftool", "mergetool"
        )
        // 任意段都丢的执行键（diff.textconv/filter.clean/gpg.program 等）。
        val execKeys = setOf(
            "command", "textconv", "driver", "program", "editor", "askpass",
            "pager", "sshcommand", "fsmonitor", "hookspath", "gitproxy",
            "difffilter", "defaultkeycommand", "uploadpack", "receivepack",
            "packobjectshook", "alternaterefscommand", "extraheader",
            "cookiefile", "mergeoptions", "twohead", "octopus", "vcs",
            "helper", "insteadof", "pushinsteadof", "showsignature",
            "allowedSignersfile".lowercase(),
            // filter clean/smudge/process 与 difftool/mergetool cmd：
            // 正常段判定已覆盖，任意段再兜一层（filter 段的已知安全
            // LFS 值在下方 when 中优先判定，不受影响）。
            "clean", "smudge", "process", "cmd"
        )
        // 按段丢的危险键：同名无害键在其它段保留（如 submodule.path）。
        val sectionDangerousKeys: Map<String, Set<String>> = mapOf(
            "core" to setOf(
                "worktree", "commondir", "attributesfile", "excludesfile",
                "gitdir", "alternates"
            ),
            "http" to setOf(
                "proxy", "sslverify", "sslcainfo", "sslcapath", "sslcert",
                "sslkey", "savecookies", "pinnedpubkey", "proxyauthmethod",
                "sslcertpasswordprotected"
            ),
            "https" to setOf(
                "proxy", "sslverify", "sslcainfo", "sslcapath", "sslcert",
                "sslkey", "savecookies", "pinnedpubkey", "proxyauthmethod",
                "sslcertpasswordprotected"
            ),
            "remote" to setOf("proxy", "promisor", "partialclonefilter"),
            "merge" to setOf("tool", "guitool", "default"),
            "diff" to setOf("external", "tool", "guitool"),
            "submodule" to setOf("recurse", "fetchrecursesubmodules"),
            "fetch" to setOf("recursesubmodules"),
            "push" to setOf("recursesubmodules")
        )
        val result = StringBuilder()
        var section = ""
        var subsection = ""
        var sectionDropped = false
        var sectionHeaderPending: String? = null
        var droppingContinuation = false
        fun emitHeaderIfPending() {
            sectionHeaderPending?.let { result.append(it).append('\n') }
            sectionHeaderPending = null
        }
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (droppingContinuation) {
                droppingContinuation = line.endsWith("\\")
                continue
            }
            val parsedHeader = parseGitConfigSectionHeader(line)
            if (parsedHeader != null) {
                section = parsedHeader.first
                subsection = parsedHeader.second
                // filter 段只可能留已知安全 LFS 值，表头延迟到首个保留键。
                sectionDropped = section in droppedSections
                sectionHeaderPending = if (sectionDropped) null else rawLine
                continue
            }
            if (sectionDropped) {
                droppingContinuation = line.endsWith("\\")
                continue
            }
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                emitHeaderIfPending()
                result.append(rawLine).append('\n')
                continue
            }
            val eq = line.indexOf('=')
            val key = (if (eq >= 0) line.substring(0, eq) else line).trim().lowercase()
            // 值按 git 语义解析（去引号/注释/转义）后判定：
            // update="!evil"、url="ext::..." 等引号形态不能绕过。
            val value = if (eq >= 0) parseGitConfigValue(line.substring(eq + 1)) else ""
            val drop = when {
                section == "filter" -> !isKnownSafeLfsFilter(subsection, key, value)
                key in execKeys -> true
                key in (sectionDangerousKeys[section] ?: emptySet()) -> true
                // submodule.<name>.update = !<command> 还原后更新子模块即执行。
                section == "submodule" && key == "update" &&
                    value.trimStart().startsWith("!") -> true
                // ext::/fd::/<helper>:: 远程助手传输 URL：fetch/push/
                // submodule update 时按命令执行，整行丢弃不保留。
                (key == "url" || key == "pushurl") &&
                    isRemoteHelperTransportUrl(value) -> true
                else -> false
            }
            if (drop) {
                droppingContinuation = line.endsWith("\\")
                continue
            }
            emitHeaderIfPending()
            if (eq >= 0 && (key == "url" || key == "pushurl")) {
                // 输出解析后的值再剥凭据：引号包裹的 URL 此前剥不掉
                // userinfo 令牌（正则锚定行首 scheme）。
                result.append(rawLine.substringBefore('=')).append("= ")
                    .append(stripUrlSecrets(value.trim())).append('\n')
                continue
            }
            result.append(rawLine).append('\n')
        }
        // 末段全部键被丢时不输出空表头；有保留键时表头已随首键输出。
        return result.toString()
    }

    /**
     * 解析 git config 段头，返回 (段名, 子段名)；非段头返回 null。
     * 认三种形态：`[section]`、`[section "subsection"]`（子段可含
     * 转义引号/反斜杠）与废弃语法 `[section.subsection]`（段名取
     * 首个点之前、子段为其余部分，git 对两者都小写化；子段可含
     * 点与斜杠，如 `[submodule.libs/foo]`）。段名一律小写。
     */
    private fun parseGitConfigSectionHeader(line: String): Pair<String, String>? {
        if (!line.startsWith("[")) return null
        var inQuote = false
        var escaped = false
        var closeIndex = -1
        for (i in 1 until line.length) {
            val c = line[i]
            when {
                escaped -> escaped = false
                inQuote && c == '\\' -> escaped = true
                c == '"' -> inQuote = !inQuote
                c == ']' && !inQuote -> {
                    closeIndex = i
                    break
                }
            }
        }
        if (closeIndex < 0) return null
        val inside = line.substring(1, closeIndex).trim()
        val quoteIndex = inside.indexOf('"')
        if (quoteIndex >= 0) {
            val section = inside.substring(0, quoteIndex).trim()
                .substringBefore(' ').substringBefore('\t').lowercase()
            val quoted = StringBuilder()
            var i = quoteIndex + 1
            while (i < inside.length) {
                val c = inside[i]
                if (c == '\\' && i + 1 < inside.length) {
                    quoted.append(inside[i + 1])
                    i += 2
                    continue
                }
                if (c == '"') break
                quoted.append(c)
                i++
            }
            return section to quoted.toString()
        }
        val dotIndex = inside.indexOf('.')
        return if (dotIndex >= 0) {
            inside.substring(0, dotIndex).trim().lowercase() to
                inside.substring(dotIndex + 1).trim().lowercase()
        } else {
            inside.substringBefore(' ').substringBefore('\t')
                .trim().lowercase() to ""
        }
    }

    /**
     * 按 git config 语义解析值：去引号（引号内外片段拼接）、
     * 处理 \\n/\\t/\\b/\\\\/\\" 转义、引号外 ; 与 # 起注释、
     * 引号外首尾空白剥离。判定危险值（!命令、ext:: URL）与
     * 输出净化 URL 都用解析结果，引号形态不能绕过。
     */
    private fun parseGitConfigValue(raw: String): String {
        val out = StringBuilder()
        var inQuote = false
        var pendingSpaces = 0
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '\\' && i + 1 < raw.length -> {
                    if (out.isNotEmpty() && pendingSpaces > 0) {
                        repeat(pendingSpaces) { out.append(' ') }
                    }
                    pendingSpaces = 0
                    when (raw[i + 1]) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'b' -> out.append('\b')
                        else -> out.append(raw[i + 1])
                    }
                    i += 2
                }
                c == '"' -> {
                    inQuote = !inQuote
                    i++
                }
                !inQuote && (c == ';' || c == '#') -> return out.toString()
                !inQuote && (c == ' ' || c == '\t') -> {
                    pendingSpaces++
                    i++
                }
                else -> {
                    if (out.isNotEmpty() && pendingSpaces > 0) {
                        repeat(pendingSpaces) { out.append(' ') }
                    }
                    pendingSpaces = 0
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * 远程助手传输 URL：`<scheme>::<address>`（ext::sh -c ...、
     * fd::、任意自定义 helper）fetch/push 时执行命令，不是普通
     * 地址。普通 `scheme://` 与 scp 形态 `git@host:path` 不算。
     */
    private fun isRemoteHelperTransportUrl(value: String): Boolean =
        Regex("^[A-Za-z][A-Za-z0-9+.-]*::").containsMatchIn(value.trim())

    /** git-lfs 标准 filter 值（与 GitCommandGuard 同一口径）净化时保留。 */
    private fun isKnownSafeLfsFilter(subsection: String, key: String, value: String): Boolean {
        if (subsection != "lfs") return false
        val normalized = value.trim().replace(Regex("\\s+"), " ")
        return when (key) {
            "clean" -> normalized == "git-lfs clean -- %f"
            "smudge" -> normalized == "git-lfs smudge -- %f"
            "process" -> normalized == "git-lfs filter-process"
            "required" -> normalized.lowercase() in setOf("true", "false")
            else -> false
        }
    }

    /** 还原的 MCP 一律禁用：stdio command 不得因还原备份被自动执行，用户手动启用。 */
    fun disableRestoredMcpServers(servers: List<McpServerConfig>): List<McpServerConfig> =
        servers.map { it.copy(enabled = false) }

    /**
     * MERGE 还原 MCP：本地已有同名 server 保留原配置，只追加备份里新增的
     * （且一律禁用）。此前 MERGE 也全量替换，会把本地 server 全部冲掉。
     */
    fun mergeRestoredMcpServers(
        existing: List<McpServerConfig>,
        incoming: List<McpServerConfig>
    ): List<McpServerConfig> {
        val existingNames = existing.map { it.name }.toSet()
        return existing + disableRestoredMcpServers(
            incoming.filter { it.name !in existingNames }
        ).distinctBy { it.name }
    }

    /**
     * MERGE 还原授权规则：本地规则保留，只追加备份里不重复的规则
     * （同 tool+pattern 已有本地决定时以本地为准，不被备份 ALLOW 覆盖）。
     */
    fun mergeRestoredPermissionRules(
        existing: List<PermissionRule>,
        incoming: List<PermissionRule>
    ): List<PermissionRule> {
        val existingKeys = existing.map { it.toolName to it.pattern }.toSet()
        return existing + incoming
            .filter { (it.toolName to it.pattern) !in existingKeys }
            .distinctBy { it.toolName to it.pattern }
    }

    /** 备份中 ALLOW 授权规则数（预览提示用）。 */
    fun allowRuleCount(meta: BackupMetadata): Int =
        meta.globalPermissionRules.count { it.decision == PermissionDecision.ALLOW }

    /**
     * 远端备份地址校验：必须 https（本机回环 http 除外，供本地调试）；
     * 拒绝 userinfo、空白/控制字符与无主机名地址，防地址注入把密码发到意外目标。
     * 返回 null 表示通过，否则返回错误键（"https_required" / "invalid"）。
     */
    fun validateRemoteEndpoint(endpoint: String): String? {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return "invalid"
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return "invalid"
        val scheme = uri.scheme?.lowercase() ?: return "invalid"
        if (scheme != "https" && scheme != "http") return "invalid"
        if (uri.userInfo != null || uri.rawQuery != null || uri.rawFragment != null) return "invalid"
        val host = uri.host?.lowercase() ?: return "invalid"
        if (host.isBlank()) return "invalid"
        if (scheme == "http" && !isLoopbackHost(host)) return "https_required"
        return null
    }

    fun isLoopbackHost(host: String): Boolean =
        host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"

    /**
     * 端点是否允许保存/使用。[allowPrivateHttp]（S3 内网 MinIO）时 http 只放行
     * 回环/私网 IP 字面量与 .local/.lan/.internal/.home.arpa 内网名；公网 http
     * 一律拒绝——SigV4 签名头、session token 与备份内容都会明文过网。
     */
    fun isEndpointAllowed(endpoint: String, allowPrivateHttp: Boolean): Boolean {
        val error = validateRemoteEndpoint(endpoint)
        if (error == null) return true
        if (!allowPrivateHttp || error != "https_required") return false
        val host = runCatching { java.net.URI(endpoint.trim()).host?.lowercase() }
            .getOrNull() ?: return false
        return isPrivateOrLoopbackHost(host)
    }

    fun isPrivateOrLoopbackHost(host: String): Boolean {
        val h = host.trim().lowercase().trimEnd('.').removeSurrounding("[", "]")
        if (isLoopbackHost(h) || h.endsWith(".local")) return true
        if (h.contains(':')) {
            // IPv6 字面量：回环/唯一本地/链路本地。
            return h == "::1" || h.startsWith("fc") || h.startsWith("fd") ||
                h.startsWith("fe8") || h.startsWith("fe9") ||
                h.startsWith("fea") || h.startsWith("feb")
        }
        val parts = h.split('.')
        if (parts.size != 4 || parts.any { it.isEmpty() || !it.all { c -> c.isDigit() } }) {
            return false
        }
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it > 255 }) return false
        val (a, b) = nums
        return a == 10 || a == 127 || (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) || (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }

    /** 远端对象名校验：只允许单段文件名，拒绝路径穿越与分隔符注入。 */
    fun isValidRemoteObjectName(name: String): Boolean =
        name.isNotBlank() && name.length <= 255 &&
            !name.contains('/') && !name.contains('\\') &&
            name != "." && name != ".." &&
            name.none { it.isISOControl() }

    /**
     * 网络备份目标的远端目录/前缀校验：拒绝 `..`/`.` 段、反斜杠与控制
     * 字符。此前 WebDAV 侧静默过滤 `..` 段，列表来源与实际操作目录
     * 可不一致；保存时直接拒绝，让用户改对。
     */
    fun isValidRemoteBasePath(basePath: String): Boolean {
        val trimmed = basePath.trim().trim('/')
        if (trimmed.isEmpty()) return true
        if (trimmed.contains('\\') || trimmed.any { it.isISOControl() }) return false
        return trimmed.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    /**
     * S3 列表 Key 是否属于目标前缀：返回单段对象名，否则 null。
     * 此前用 removePrefix 剥前缀，不带前缀的 Key 会被原样列出，
     * 下载/删除时却拼上前缀操作到另一个对象（列表来源与操作目标不一致）。
     */
    fun remoteObjectNameFromS3Key(key: String, prefix: String): String? {
        val normalizedPrefix = prefix.trim().trim('/')
        val name = if (normalizedPrefix.isEmpty()) {
            key
        } else {
            if (!key.startsWith("$normalizedPrefix/")) return null
            key.removePrefix("$normalizedPrefix/")
        }
        return name.takeIf { isValidRemoteObjectName(it) }
    }

    /**
     * WebDAV PROPFIND href 是否属于目标目录：返回解码后的单段文件名，
     * 否则 null。href 可能是绝对 URL 或带服务端路径前缀的绝对路径，
     * 要求主机与 endpoint 一致（绝对 URL 时）、路径段以
     * 「basePath 段 + 文件名」结尾，防止列表混入其它目录/主机的条目后
     * 下载/删除却操作到目标目录下的同名文件。
     */
    fun remoteObjectNameFromWebDavHref(
        href: String,
        endpoint: String,
        basePath: String,
        decodeSegment: (String) -> String
    ): String? {
        val trimmed = href.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        val path = if (trimmed.contains("://")) {
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
            val endpointUri = runCatching { java.net.URI(endpoint.trim()) }.getOrNull()
                ?: return null
            if (!uri.host.equals(endpointUri.host, ignoreCase = true)) return null
            if (!uri.scheme.equals(endpointUri.scheme, ignoreCase = true)) return null
            uri.rawPath ?: return null
        } else {
            trimmed.substringBefore('?').substringBefore('#')
        }
        val segments = path.split('/').filter { it.isNotEmpty() }.map(decodeSegment)
        if (segments.isEmpty()) return null
        val dirSegments = basePath.trim().trim('/')
            .split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (segments.size < dirSegments.size + 1) return null
        if (segments.takeLast(dirSegments.size + 1).dropLast(1) != dirSegments) return null
        return segments.last().takeIf { isValidRemoteObjectName(it) }
    }
}

/**
 * 还原回滚报告：只记录真正成功退回的段，失败段单独列出，
 * 避免日志把「尝试过」高报成「已回滚」掩盖残留状态。
 */
class RollbackReport {
    private val succeeded = mutableListOf<String>()
    private val failed = mutableListOf<String>()
    private val partial = mutableListOf<String>()

    fun record(section: String, success: Boolean) {
        if (success) {
            if (section !in succeeded) succeeded += section
            failed -= section
        } else if (section !in failed) {
            failed += section
        }
    }

    /**
     * 记录「部分回滚」：段本身执行完，但有内容还原前未捕获
     * （如配置目录超 256MB 副本上限未复制的文件被还原覆盖后
     * 无法退回原内容）。此前这类静默部分回滚被报成整段成功。
     */
    fun recordPartial(note: String) {
        if (note !in partial) partial += note
    }

    val hasFailures: Boolean get() = failed.isNotEmpty() || partial.isNotEmpty()

    fun summary(): String {
        val ok = succeeded.joinToString("、").ifBlank { "无（尚未写入）" }
        val parts = mutableListOf(ok)
        if (partial.isNotEmpty()) parts += "部分回滚：${partial.joinToString("；")}"
        if (failed.isNotEmpty()) parts += "回滚失败：${failed.joinToString("、")}"
        return parts.joinToString("；")
    }
}

/**
 * jsonl 总行数预算：会话/消息/待办三表合计计数（上限语义是总量，
 * 逐文件各自计数会让三表各塞满上限绕过总量限制）。
 */
class JsonlRowBudget(private val maxRows: Int = BackupSecurity.MAX_JSONL_ROWS) {
    var rows: Int = 0
        private set

    /** 计入一行，超限抛 [BackupCorruptedException]。 */
    fun addRow() {
        if (++rows > maxRows) throw BackupCorruptedException()
    }
}
