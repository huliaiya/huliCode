package com.hulicode.feature.backup.domain

import com.hulicode.feature.agent.domain.mcp.McpServerConfig
import com.hulicode.feature.agent.domain.permission.PermissionDecision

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
    val unknownEntries: Int = 0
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
        if (meta.promptFiles.isNotEmpty() || meta.agentDefinitions.isNotEmpty()) categories += RestoreCategory.PROMPTS
        if (meta.plugins.isNotEmpty() || scan.pluginIds.isNotEmpty()) categories += RestoreCategory.PLUGINS
        if (meta.includesAppSettings) categories += RestoreCategory.APP_SETTINGS
        if (meta.gitCredentials.isNotEmpty() || meta.genericCredentials.isNotEmpty()) {
            categories += RestoreCategory.CREDENTIALS
        }
        if (scan.hasChatHistory) categories += RestoreCategory.CHAT_HISTORY
        if (scan.workspaceFiles.isNotEmpty()) categories += RestoreCategory.WORKSPACE_FILES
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
            RestoreCategory.PROMPTS
        ).forEach { if (it in available) high += it }
        // 应用设置本身不高危，但带 AUTO 权限模式时按高危处理。
        if (RestoreCategory.APP_SETTINGS in available && hasAutoPermissionMode(meta)) {
            high += RestoreCategory.APP_SETTINGS
        }
        // 供应商带密钥或自定义 baseUrl 时可把流量劫持到第三方，按高危处理。
        if (RestoreCategory.PROVIDERS in available &&
            meta.providers.any { it.apiKey.isNotBlank() || !it.apiKeys.isNullOrBlank() }
        ) {
            high += RestoreCategory.PROVIDERS
        }
        return high
    }

    /** 备份是否试图把会话权限模式设为 AUTO（最高权限）。 */
    fun hasAutoPermissionMode(meta: BackupMetadata): Boolean =
        meta.defaultSessionMode.equals("AUTO", ignoreCase = true) ||
            meta.startupSessionMode.equals("AUTO", ignoreCase = true)

    /** 预览默认勾选：全部可用类别减去高危类别。 */
    fun defaultSelectedCategories(meta: BackupMetadata, scan: BackupTarScan): Set<RestoreCategory> =
        availableCategories(meta, scan) - highRiskCategories(meta, scan)

    /**
     * 明文备份是否实际携带凭证/密钥（不看 includes* 标记看内容）：
     * Git/通用凭证、供应商 API Key、远程连接密码、私钥口令、代理密码、
     * MCP env/headers 值、推送 webhook/SMTP 密码。命中时明文导入直接拒绝。
     */
    fun plaintextSecretsPresent(meta: BackupMetadata): Boolean {
        if (meta.gitCredentials.any {
                it.token.isNotBlank() || it.sshPrivateKey.isNotBlank() || it.oauthRefreshToken.isNotBlank()
            }
        ) return true
        if (meta.genericCredentials.any { it.secret.isNotBlank() }) return true
        if (meta.providers.any {
                it.apiKey.isNotBlank() || !it.apiKeys.isNullOrBlank() || !it.scriptParams.isNullOrBlank()
            }
        ) return true
        if (meta.remoteConnections.any { it.authData.isNotBlank() || !it.passphrase.isNullOrBlank() }) return true
        if (!meta.proxyConfig?.password.isNullOrBlank()) return true
        if (meta.mcpServers.any { server ->
                server.env.values.any { it.isNotBlank() } ||
                    server.headers.values.any { it.isNotBlank() }
            }
        ) return true
        val push = meta.pushNotification
        if (push != null && (!push.smtpPassword.isNullOrBlank() || push.webhookUrl.isNotBlank())) return true
        return false
    }

    /** 未勾选「包含密钥」导出时剥离 MCP env/headers 的值（保留键名便于用户回填）。 */
    fun stripMcpSecrets(servers: List<McpServerConfig>): List<McpServerConfig> =
        servers.map { server ->
            server.copy(
                env = server.env.mapValues { "" },
                headers = server.headers.mapValues { "" }
            )
        }

    /** 还原的 MCP 一律禁用：stdio command 不得因还原备份被自动执行，用户手动启用。 */
    fun disableRestoredMcpServers(servers: List<McpServerConfig>): List<McpServerConfig> =
        servers.map { it.copy(enabled = false) }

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
        if (uri.userInfo != null) return "invalid"
        val host = uri.host?.lowercase() ?: return "invalid"
        if (host.isBlank()) return "invalid"
        if (scheme == "http" && !isLoopbackHost(host)) return "https_required"
        return null
    }

    fun isLoopbackHost(host: String): Boolean =
        host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"

    /** 远端对象名校验：只允许单段文件名，拒绝路径穿越与分隔符注入。 */
    fun isValidRemoteObjectName(name: String): Boolean =
        name.isNotBlank() && name.length <= 255 &&
            !name.contains('/') && !name.contains('\\') &&
            name != "." && name != ".." &&
            name.none { it.isISOControl() }
}
