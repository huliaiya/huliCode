package com.hulicode.feature.settings.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.hulicode.core.net.ProxyType
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.agent.data.local.database.AgentDatabase
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.KeyRotationStrategy
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.sanitized
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
import com.hulicode.feature.settings.data.notification.QuotaResetNotifier
import com.hulicode.feature.settings.domain.service.isHuliGatewayProviderIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Singleton
class AIProviderRepositoryImpl @Inject constructor(
    private val aiProviderDao: AIProviderDao,
    private val agentDatabase: AgentDatabase,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter,
    @param:ApplicationContext private val context: Context
) : AIProviderRepository {

    /**
     * 公益站账号令牌已不在任何供应商上（删供应商/清令牌/改地址离开网关）时，
     * 取消额度重置通知排程并清资料缓存，避免令牌撤销后午夜还发通知。
     * 仅在本次变更触及公益站供应商时调用；仍有带令牌的公益站供应商则不动。
     */
    private suspend fun cancelQuotaResetIfNoAccountToken() {
        val hasToken = aiProviderDao.getAllProvidersOnce().any { provider ->
            isHuliGatewayProviderIdentity(provider.id, provider.baseUrl) &&
                KeystoreCipher.decryptString(provider.apiKey).isNotBlank()
        }
        if (!hasToken) {
            HuliAccountProfileStore(context).clear()
            QuotaResetNotifier.onLoggedOut(context)
        }
    }

    private companion object {
        const val TAG = "AIProviderRepo"
        /** 整行写互斥：保存/删除/改 Key 共用，防删除与保存竞态把已删供应商写回。 */
        private val saveMutex = kotlinx.coroutines.sync.Mutex()
        fun encodeModels(models: List<String>): String = json.encodeToString(models)
        fun decodeModels(raw: String): List<String> =
            if (raw.trimStart().startsWith("[")) runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
            else raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        private val json = Json { ignoreUnknownKeys = true }

        private fun encodeMap(map: Map<String, String>): String =
            if (map.isEmpty()) "" else json.encodeToString(map)

        private fun decodeMap(raw: String): Map<String, String>? =
            if (raw.isBlank()) emptyMap()
            else runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()

        /**
         * 库里该列非空却解不出 map，且编辑页没带来新值时返回原列不动：
         * 设置页以读出的空 map 为基底整行回写，放行会把这一列覆盖成空。
         */
        private fun keepUnreadableColumn(stored: String?, incoming: Map<String, String>): String? {
            if (incoming.isNotEmpty()) return null
            if (stored.isNullOrBlank()) return null
            val decrypted = KeystoreCipher.decryptString(stored)
            // 解密失败（密文非空却解出空串）或解出内容不是合法 map：
            // 编辑页以空 map 为基底回写时保留原列，不能覆盖成空。
            val unreadable = decrypted.isBlank() ||
                (decrypted.isNotBlank() && decodeMap(decrypted) == null)
            return if (unreadable) stored else null
        }

        /**
         * 秘密列同理：空明文落库就是空串（encryptString 不加密空串），
         * 故库里是非空密文却解出空串 = 解密失败。此时传入空值多半是
         * 「读出为空」的回写，保留原密文；可正常解密时传入空值是用户
         * 主动清空，照常写入。
         */
        private fun keepUnreadableSecret(stored: String?, incoming: String): String? {
            if (incoming.isNotEmpty() || stored.isNullOrBlank()) return null
            return if (KeystoreCipher.decryptString(stored).isBlank()) stored else null
        }

        private fun keepUnreadableKeys(
            stored: String?,
            incoming: List<*>
        ): String? {
            if (incoming.isNotEmpty() || stored.isNullOrBlank()) return null
            return if (KeystoreCipher.decryptString(stored).isBlank()) stored else null
        }
    }

    override fun getAllProviders(): Flow<List<AIProviderConfig>> {
        return aiProviderDao.getAllProviders().map { entities ->
            entities.map { it.toDomainModel() }
        }.flowOn(Dispatchers.IO)
    }

    override suspend fun getProviderById(id: String): AIProviderConfig? = withContext(Dispatchers.IO) {
        aiProviderDao.getProviderById(id)?.toDomainModel()
    }

    /**
     * 保存提供商。排序值以数据库当前值为准（重排可能异步持久化，UI 传入的
     * sortOrder 可能陈旧，直接使用会撤销刚完成的排序）；新提供商取最大排序 +1。
     */
    override suspend fun saveProvider(provider: AIProviderConfig): Unit = saveMutex.withLock { saveProviderLocked(provider) }
    private suspend fun saveProviderLocked(provider: AIProviderConfig): Unit = withContext(Dispatchers.IO) {
        var touchesHuliAccount = isHuliGatewayProviderIdentity(provider.id, provider.baseUrl)
        agentDatabase.withTransaction {
            val current = aiProviderDao.getProviderById(provider.id)
            if (current != null &&
                isHuliGatewayProviderIdentity(current.id, current.baseUrl)
            ) {
                touchesHuliAccount = true
            }
            val sortOrder = current?.sortOrder ?: (aiProviderDao.getMaxSortOrder() + 1)
            FileLogger.i(TAG, "保存提供商 id=${provider.id} name=${provider.name} sortOrder=$sortOrder")
            aiProviderDao.insertProvider(provider.copy(sortOrder = sortOrder).sanitized().toEntity(current))
        }
        if (touchesHuliAccount) cancelQuotaResetIfNoAccountToken()
        // 并发上限调高立即放行排队请求，不等当前请求结束。
        requestConcurrencyLimiter.updateLimit(provider.id, provider.maxConcurrentRequests)
    }

    /**
     * 按传入顺序重排提供商。只写 id + sortOrder 两列，
     * 避免整行 REPLACE 覆盖并发修改的其它字段（如 apiKey/模型列表）。
     */
    override suspend fun reorderProviders(providers: List<AIProviderConfig>) {
        FileLogger.d(TAG, "重排提供商 共 ${providers.size} 个")
        agentDatabase.withTransaction {
            providers.forEachIndexed { index, p -> aiProviderDao.updateSortOrder(p.id, index) }
        }
    }

    override suspend fun deleteProvider(id: String): Unit = saveMutex.withLock {
        FileLogger.i(TAG, "删除提供商 id=$id")
        val existing = aiProviderDao.getProviderById(id)
        aiProviderDao.deleteProvider(id)
        // 清权威并发上限：同 id 重建不继承已删供应商的旧上限。
        requestConcurrencyLimiter.removeLimit(id)
        if (existing != null &&
            isHuliGatewayProviderIdentity(existing.id, existing.baseUrl)
        ) {
            cancelQuotaResetIfNoAccountToken()
        }
    }

    /** 批量删除：单事务提交，任一条失败整体回滚，避免删一半留下脏列表。 */
    override suspend fun deleteProviders(ids: Collection<String>): Unit =
        saveMutex.withLock {
            withContext(Dispatchers.IO) {
                if (ids.isEmpty()) return@withContext
                FileLogger.i(TAG, "批量删除提供商 ${ids.size} 个: ${ids.joinToString()}")
                val touchesHuliAccount = aiProviderDao.getAllProvidersOnce().any {
                    it.id in ids && isHuliGatewayProviderIdentity(it.id, it.baseUrl)
                }
                agentDatabase.withTransaction { aiProviderDao.deleteProviders(ids) }
                requestConcurrencyLimiter.removeLimits(ids)
                if (touchesHuliAccount) cancelQuotaResetIfNoAccountToken()
            }
        }

    override suspend fun setProvidersEnabled(ids: Collection<String>, isEnabled: Boolean): Unit = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext
        FileLogger.i(TAG, "批量设置提供商状态 ${ids.size} 个 isEnabled=$isEnabled")
        agentDatabase.withTransaction { aiProviderDao.setProvidersEnabled(ids, isEnabled) }
    }

    override suspend fun setSelectedModel(id: String, model: String) {
        FileLogger.i(TAG, "切换模型 provider=$id model=$model")
        aiProviderDao.setSelectedModel(id, model)
    }

    override suspend fun setProviderApiKey(id: String, apiKey: String): Unit =
        saveMutex.withLock {
            FileLogger.i(TAG, "更新提供商 API Key id=$id")
            val existing = aiProviderDao.getProviderById(id)
            aiProviderDao.setProviderApiKey(id, KeystoreCipher.encryptString(apiKey))
            if (existing != null &&
                isHuliGatewayProviderIdentity(existing.id, existing.baseUrl)
            ) {
                cancelQuotaResetIfNoAccountToken()
            }
        }

    override suspend fun updateModels(id: String, models: List<String>) {
        FileLogger.d(TAG, "更新模型列表 provider=$id 共 ${models.size} 个")
        aiProviderDao.setModels(id, encodeModels(models))
    }

    override suspend fun setProviderEnabled(id: String, isEnabled: Boolean) {
        FileLogger.i(TAG, "设置提供商状态 provider=$id isEnabled=$isEnabled")
        aiProviderDao.setProviderEnabled(id, isEnabled)
    }

    private fun AIProviderEntity.toDomainModel(): AIProviderConfig {
        val modelList = decodeModels(models)
        return AIProviderConfig(
            id = id,
            name = name,
            type = try { ProviderType.valueOf(type) } catch (e: Exception) { ProviderType.OPENAI },
            apiKey = KeystoreCipher.decryptString(apiKey),
            multiKeyEnabled = multiKeyEnabled,
            apiKeys = decodeProviderKeys(KeystoreCipher.decryptString(apiKeys)),
            keyRotationStrategy = runCatching { KeyRotationStrategy.valueOf(keyRotationStrategy) }
                .getOrDefault(KeyRotationStrategy.SEQUENTIAL),
            keyFailoverThreshold = keyFailoverThreshold,
            keyCooldownMinutes = keyCooldownMinutes,
            keySwitchStatusCodes = keySwitchStatusCodes
                .split(",").mapNotNull { it.trim().toIntOrNull() }.distinct(),
            maxConcurrentRequests = maxConcurrentRequests.coerceIn(0, 1024),
            baseUrl = baseUrl,
            defaultModel = defaultModel.takeIf { it in modelList } ?: modelList.firstOrNull().orEmpty(),
            models = modelList,
            selectedModel = selectedModel.takeIf { it in modelList } ?: defaultModel.takeIf { it in modelList } ?: modelList.firstOrNull().orEmpty(),
            isEnabled = isEnabled,
            useFullUrl = useFullUrl,
            useResponseApi = useResponseApi,
            useResponseWebSocket = useResponseWebSocket,
            anthropicCacheBreakpoints = anthropicCacheBreakpoints,
            openaiChatCacheKey = openaiChatCacheKey,
            dashboardScriptPath = dashboardScriptPath,
            dashboardRefreshInterval = dashboardRefreshInterval,
            sortOrder = sortOrder,
            proxyEnabled = proxyEnabled,
            proxyType = runCatching { ProxyType.valueOf(proxyType) }.getOrDefault(ProxyType.HTTP),
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            proxyUsername = proxyUsername,
            proxyPassword = KeystoreCipher.decryptString(proxyPassword),
            customHeaders = decodeMap(KeystoreCipher.decryptString(customHeaders)) ?: emptyMap(),
            scriptParams = decodeMap(KeystoreCipher.decryptString(scriptParams)) ?: emptyMap(),
            vendorProfileId = vendorProfileId
        ).sanitized()
    }

    private fun AIProviderConfig.toEntity(current: AIProviderEntity?): AIProviderEntity {
        return AIProviderEntity(
            id = id,
            name = name,
            type = type.name,
            apiKey = keepUnreadableSecret(current?.apiKey, apiKey)
                ?: KeystoreCipher.encryptString(apiKey),
            multiKeyEnabled = multiKeyEnabled,
            apiKeys = keepUnreadableKeys(current?.apiKeys, apiKeys)
                ?: KeystoreCipher.encryptString(encodeProviderKeys(apiKeys)),
            keyRotationStrategy = keyRotationStrategy.name,
            keyFailoverThreshold = keyFailoverThreshold,
            keyCooldownMinutes = keyCooldownMinutes,
            keySwitchStatusCodes = keySwitchStatusCodes.joinToString(","),
            maxConcurrentRequests = maxConcurrentRequests.coerceIn(0, 1024),
            baseUrl = baseUrl,
            useFullUrl = useFullUrl,
            defaultModel = defaultModel.takeIf { it in models } ?: models.firstOrNull().orEmpty(),
            models = encodeModels(models),
            selectedModel = selectedModel,
            isEnabled = isEnabled,
            useResponseApi = useResponseApi,
            useResponseWebSocket = useResponseWebSocket,
            anthropicCacheBreakpoints = anthropicCacheBreakpoints,
            openaiChatCacheKey = openaiChatCacheKey,
            dashboardScriptPath = dashboardScriptPath,
            dashboardRefreshInterval = dashboardRefreshInterval,
            sortOrder = sortOrder,
            proxyEnabled = proxyEnabled,
            proxyType = proxyType.name,
            proxyHost = proxyHost,
            proxyPort = proxyPort,
            proxyUsername = proxyUsername,
            proxyPassword = keepUnreadableSecret(current?.proxyPassword, proxyPassword)
                ?: KeystoreCipher.encryptString(proxyPassword),
            customHeaders = keepUnreadableColumn(current?.customHeaders, customHeaders)
                ?: KeystoreCipher.encryptString(encodeMap(customHeaders)),
            scriptParams = keepUnreadableColumn(current?.scriptParams, scriptParams)
                ?: KeystoreCipher.encryptString(encodeMap(scriptParams)),
            vendorProfileId = vendorProfileId
        )
    }
}
