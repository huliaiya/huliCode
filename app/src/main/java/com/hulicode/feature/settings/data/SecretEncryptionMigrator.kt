package com.hulicode.feature.settings.data

import android.content.Context
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.execution.domain.ContainerSettings
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_BASE_URL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_GATE_ID
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MODEL
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_PROFILE_ID
import com.hulicode.feature.agent.domain.provider.model.hasAuthHeader
import com.hulicode.feature.agent.domain.provider.model.isFreeGatewayHost
import com.hulicode.feature.agent.domain.provider.model.isLegacyHuliGatewayProvider
import com.hulicode.feature.agent.domain.provider.model.providerKeyBaseUrlsFromStorage
import com.hulicode.feature.settings.data.repository.ProxySettingsRepository
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.workspace.data.local.dao.RemoteConnectionDao
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 一次性把历史明文的敏感字段加密回写：提供商 API Key（及代理密码、自定义请求头、脚本参数）、
 * 远程连接的密码/passphrase/InstaBox token、SSH 私钥文件、全局代理密码、
 * 推送 webhook URL、容器 profile env 值。改 Keystore 加密后需补齐存量数据。
 *
 * 幂等：已加密的字段跳过，可重复调用。
 */
@Singleton
class SecretEncryptionMigrator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val aiProviderDao: AIProviderDao,
    private val remoteConnectionDao: RemoteConnectionDao,
    private val proxySettingsRepository: ProxySettingsRepository,
    private val pushNotificationSettingsRepository: PushNotificationSettingsRepository,
    private val containerSettings: ContainerSettings
) {
    private companion object {
        const val TAG = "SecretEncryptionMigrator"
    }

    suspend fun migrateIfNeeded() = withContext(Dispatchers.IO) {
        runCatching { migrateProviders() }.onFailure { FileLogger.w(TAG, "迁移 provider 敏感字段失败", it) }
        runCatching { migrateConnections() }.onFailure { FileLogger.w(TAG, "迁移连接敏感字段失败", it) }
        runCatching { migrateSshKeys() }.onFailure { FileLogger.w(TAG, "迁移 SSH 私钥文件失败", it) }
        runCatching { proxySettingsRepository.migratePlaintextPassword() }
            .onFailure { FileLogger.w(TAG, "迁移代理密码失败", it) }
        runCatching { pushNotificationSettingsRepository.migratePlaintextSecrets() }
            .onFailure { FileLogger.w(TAG, "迁移推送 webhook 失败", it) }
        runCatching { containerSettings.migratePlaintextEnv() }
            .onFailure { FileLogger.w(TAG, "迁移容器 env 失败", it) }
    }

    /** 已加密则原样返回，未加密则加密（幂等）。 */
    private fun enc(value: String): String =
        if (KeystoreCipher.isEncryptedString(value)) value else KeystoreCipher.encryptString(value)

    /**
     * 不可读密文只告警不清除：解密失败可能是 Keystore 临时故障，
     * 清掉会把「暂时解不出」变成永久丢失（仓储层 keepUnreadable
     * 同口径保留原密文）。但必须可观测：记录供应商 id 与列名
     * （不记值），用户据此知道要重新填写，而不是静默呈现为空。
     * 存量账号/免费条目的不可读密文已在上方 legacy/free 分支
     * 整行清理，不走这里。
     */
    private fun encOrWarnUnreadable(providerId: String, column: String, value: String): String {
        if (value.isNotBlank() && !KeystoreCipher.isDecryptableString(value)) {
            FileLogger.w(TAG, "供应商 $providerId 的 $column 密文不可读，已保留原密文，请重新填写该密钥")
        }
        return enc(value)
    }

    private suspend fun migrateProviders() {
        val providers = aiProviderDao.getAllProvidersOnce()
        val migrated = providers.map { p ->
            // 存量账号供应商物理清理（迁移 73 的兜底，覆盖迁移后旧备份还原复活的条目）：
            // 改写为免费预设并清空令牌列，不再只是读侧遮蔽。
            // 鉴权头判定收窄：能解出时只认鉴权类头，非鉴权头（User-Agent 等）
            // 不触发改写；密文不可读时 fail-closed 按带令牌算。
            val headersPlain = KeystoreCipher.decryptString(p.customHeaders)
            val hasAuth = when {
                p.customHeaders.isBlank() -> false
                headersPlain.isBlank() -> true
                else -> runCatching {
                    val obj = org.json.JSONObject(headersPlain)
                    hasAuthHeader(obj.keys().asSequence().associateWith { obj.optString(it) })
                }.getOrDefault(true)
            }
            val legacy = isLegacyHuliGatewayProvider(
                id = p.id,
                baseUrl = p.baseUrl,
                // scriptParams/userAgent/面板脚本也可能驻留旧令牌；
                // 密文字段 SQL LIKE 看不见内容，这里解密后判定，
                // 不可读密文（解出空）同样按带令牌 fail-closed。
                hasToken = p.apiKey.isNotBlank() || p.apiKeys.isNotBlank() ||
                    hasAuth || p.proxyPassword.isNotBlank() ||
                    p.scriptParams.isNotBlank() || p.userAgent.isNotBlank() ||
                    p.dashboardScriptPath.isNotBlank(),
                vendorProfileId = p.vendorProfileId,
                keyBaseUrls = providerKeyBaseUrlsFromStorage(
                    KeystoreCipher.decryptString(p.apiKeys)
                )
            )
            // 免费条目物理清理：免费主机 +（免费档案或模型锁定）却驻留
            // Key/多 Key/脚本参数/面板脚本时一并清，不只靠读侧 sanitized 遮蔽。
            // aiapi 填 Key 是付费通道（SVIP 多模型），不清理；只清内置免费条目
            // 与空 Key 免费条目上驻留的脚本/鉴权头等附带字段。
            // 内置免费条目已填付费 Key（aiapi 同址双通道）是付费条目，
            // 启动清理不得清 Key——此前无条件清，更新/重启后用户要重新填。
            val builtinPaid = p.id == FREE_PROVIDER_GATE_ID &&
                isFreeGatewayHost(p.baseUrl) &&
                (p.apiKey.isNotBlank() || p.apiKeys.isNotBlank())
            val freeWithSecrets = !builtinPaid && isFreeGatewayHost(p.baseUrl) &&
                (p.defaultModel.trim() == FREE_PROVIDER_MODEL ||
                    p.selectedModel.trim() == FREE_PROVIDER_MODEL) &&
                (p.id == FREE_PROVIDER_GATE_ID ||
                    (p.apiKey.isBlank() && p.apiKeys.isBlank() &&
                        (p.scriptParams.isNotBlank() || p.dashboardScriptPath.isNotBlank() ||
                            hasAuth || p.baseUrl != FREE_PROVIDER_BASE_URL)))
            if (legacy || freeWithSecrets) {
                p.copy(
                    name = "免费模型",
                    type = "OPENAI",
                    apiKey = "",
                    multiKeyEnabled = false,
                    apiKeys = "",
                    keySwitchStatusCodes = "",
                    maxConcurrentRequests = FREE_PROVIDER_MAX_CONCURRENT_REQUESTS,
                    baseUrl = FREE_PROVIDER_BASE_URL,
                    defaultModel = FREE_PROVIDER_MODEL,
                    models = "[\"$FREE_PROVIDER_MODEL\"]",
                    selectedModel = FREE_PROVIDER_MODEL,
                    useFullUrl = false,
                    useResponseApi = false,
                    useResponseWebSocket = false,
                    dashboardScriptPath = "",
                    customHeaders = "",
                    // 代理凭据只清存量账号条目；普通免费条目的用户代理保留（密码照常加密）。
                    proxyEnabled = if (legacy) false else p.proxyEnabled,
                    proxyHost = if (legacy) "" else p.proxyHost,
                    proxyPort = if (legacy) 0 else p.proxyPort,
                    proxyUsername = if (legacy) "" else p.proxyUsername,
                    proxyPassword = if (legacy) "" else enc(p.proxyPassword),
                    scriptParams = "",
                    vendorProfileId = FREE_PROVIDER_PROFILE_ID
                )
            } else p.copy(
                apiKey = encOrWarnUnreadable(p.id, "apiKey", p.apiKey),
                apiKeys = encOrWarnUnreadable(p.id, "apiKeys", p.apiKeys),
                proxyPassword = encOrWarnUnreadable(p.id, "proxyPassword", p.proxyPassword),
                customHeaders = encOrWarnUnreadable(p.id, "customHeaders", p.customHeaders),
                scriptParams = encOrWarnUnreadable(p.id, "scriptParams", p.scriptParams),
                // 内置条目转付费后档案转自定义，与清洗侧付费保留口径一致。
                vendorProfileId = if (builtinPaid) null else p.vendorProfileId
            )
        }
        providers.zip(migrated).forEach { (orig, mig) ->
            if (orig == mig) return@forEach
            val current = aiProviderDao.getProviderById(orig.id) ?: return@forEach
            // Only write if row unchanged since read; otherwise next run migrates new values.
            if (current == orig) aiProviderDao.insertProvider(mig)
        }
    }

    private suspend fun migrateConnections() {
        val connections = remoteConnectionDao.getAllConnectionsOnce()
        val migrated = connections.map { c ->
            // InstaBox token 有两种存法：authType=NONE 时 token 在 authData；
            // 更旧版本把 ibssh_ token 直接当 username 明文存。两者都收敛为
            // authData 加密、username 只留占位名，不再明文驻留 Room。
            val usernameIsToken = c.username.startsWith("ibssh_")
            val tokenPlain = when {
                usernameIsToken && c.authData.isBlank() -> c.username
                c.authType.equals("NONE", ignoreCase = true) -> c.authData
                else -> null
            }
            c.copy(
                username = if (usernameIsToken) "instabox" else c.username,
                authType = if (usernameIsToken) "NONE" else c.authType,
                authData = when {
                    tokenPlain != null -> enc(tokenPlain)
                    c.authType.equals("PASSWORD", ignoreCase = true) -> enc(c.authData)
                    else -> c.authData
                },
                passphrase = c.passphrase?.let { enc(it) }
            )
        }
        connections.zip(migrated).forEach { (orig, mig) ->
            if (orig == mig) return@forEach
            val current = remoteConnectionDao.getConnectionById(orig.id) ?: return@forEach
            if (current == orig) remoteConnectionDao.insertConnection(mig)
        }
    }

    private fun migrateSshKeys() {
        val files = File(context.filesDir, "ssh_keys").listFiles() ?: return
        var count = 0
        files.forEach { file ->
            if (!file.isFile) return@forEach
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@forEach
            if (!KeystoreCipher.isEncryptedBytes(bytes)) {
                runCatching {
                    val tmp = File.createTempFile(file.name + "-", ".tmp", file.parentFile)
                    try {
                        tmp.writeBytes(KeystoreCipher.encryptBytes(bytes))
                        java.nio.file.Files.move(tmp.toPath(), file.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    } finally { tmp.delete() }
                }
                    .onSuccess { count++ }
                    .onFailure { FileLogger.w(TAG, "加密私钥文件失败: ${file.name}", it) }
            }
        }
        if (count > 0) FileLogger.i(TAG, "已加密 $count 个 SSH 私钥文件")
    }
}
