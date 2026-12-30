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
import com.hulicode.feature.agent.data.provider.FreeModelDailyQuota
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_PROFILE_ID
import com.hulicode.feature.agent.domain.provider.model.LEGACY_HULI_GATEWAY_PROVIDER_ID
import com.hulicode.feature.agent.domain.provider.model.isFreeGatewayHost
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_BASE_URL
import com.hulicode.feature.agent.domain.provider.model.concurrencyGateId
import com.hulicode.feature.agent.domain.provider.model.effectiveMaxConcurrentRequests
import com.hulicode.feature.agent.domain.provider.model.suppressesBuiltinFreeProvider
import com.hulicode.feature.agent.domain.provider.model.sanitized
import com.hulicode.feature.agent.domain.repository.AIProviderRepository
import com.hulicode.feature.settings.data.local.dao.AIProviderDao
import com.hulicode.feature.settings.data.local.entity.AIProviderEntity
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
    @param:ApplicationContext context: Context
) : AIProviderRepository {

    /**
     * 内置免费条目未落库时的停用/删除状态持久化：停用注入为已停用条目
     * （可再启用），删除不再注入。落库条目以数据库行为准，不看这里。
     */
    private val builtinStatePrefs =
        context.getSharedPreferences(BUILTIN_STATE_PREFS, Context.MODE_PRIVATE)

    private fun builtinState(): String? = builtinStatePrefs.getString(KEY_BUILTIN_STATE, null)

    private fun setBuiltinState(state: String?) {
        // 同步提交：停用/删除后立即杀进程也不能让内置条目复活。
        val editor = builtinStatePrefs.edit()
        if (state == null) editor.remove(KEY_BUILTIN_STATE) else editor.putString(KEY_BUILTIN_STATE, state)
        editor.commit()
    }

    private companion object {
        const val TAG = "AIProviderRepo"
        const val BUILTIN_STATE_PREFS = "builtin_free_provider_state"
        const val KEY_BUILTIN_STATE = "state"
        const val BUILTIN_STATE_DISABLED = "disabled"
        const val BUILTIN_STATE_DELETED = "deleted"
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
            withBuiltinFreeProvider(entities.map { it.toDomainModel() })
        }.flowOn(Dispatchers.IO)
    }

    override suspend fun getProviderById(id: String): AIProviderConfig? = withContext(Dispatchers.IO) {
        aiProviderDao.getProviderById(id)?.toDomainModel()
            ?: builtinFreeProvider().takeIf {
                it.id == id && builtinState() != BUILTIN_STATE_DELETED &&
                    aiProviderDao.getAllProvidersOnce()
                        .none { entity -> entity.toDomainModel().suppressesBuiltinFreeProvider() }
            }
    }

    /**
     * 内置免费模型开箱预置：不用用户自己添加供应商、不用填 Key，模型选择里直接可见。
     * 数据库里已有抑制注入的条目（内置 id / 免费档案——哪怕已停用或被改坏 /
     * 精确同源地址）时不再注入；未落库时停用/删除状态持久化在
     * [builtinStatePrefs]：停用注入为已停用条目，删除不再注入。
     */
    private fun withBuiltinFreeProvider(providers: List<AIProviderConfig>): List<AIProviderConfig> {
        // 内置 id 已落库（哪怕已填 Key 转付费）时绝不再注入同 id 的空 Key
        // 免费份，否则列表出现两条同 id、用户以为 Key 被清要重新填。
        if (providers.any { it.id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID }) return providers
        if (providers.any { it.suppressesBuiltinFreeProvider() }) return providers
        if (builtinState() == BUILTIN_STATE_DELETED) return providers
        return listOf(builtinFreeProvider()) + providers
    }

    private fun builtinFreeProvider(): AIProviderConfig = AIProviderConfig(
        id = FreeModelDailyQuota.BUILTIN_PROVIDER_ID,
        name = "免费模型",
        type = ProviderType.OPENAI,
        apiKey = "",
        // 内置默认并发 2（不是 0=不限）：开箱即按免费通道小并发排队。
        maxConcurrentRequests = FREE_PROVIDER_MAX_CONCURRENT_REQUESTS,
        baseUrl = FreeModelDailyQuota.FREE_GATEWAY_BASE_URL,
        defaultModel = FreeModelDailyQuota.FREE_MODEL_ID,
        models = listOf(FreeModelDailyQuota.FREE_MODEL_ID),
        selectedModel = FreeModelDailyQuota.FREE_MODEL_ID,
        isEnabled = builtinState() != BUILTIN_STATE_DISABLED,
        sortOrder = -1,
        vendorProfileId = FreeModelDailyQuota.VENDOR_PROFILE_ID
    )

    /**
     * 保存提供商。排序值以数据库当前值为准（重排可能异步持久化，UI 传入的
     * sortOrder 可能陈旧，直接使用会撤销刚完成的排序）；新提供商取最大排序 +1。
     */
    override suspend fun saveProvider(provider: AIProviderConfig): Unit = saveMutex.withLock { saveProviderLocked(provider) }

    /**
     * 内置免费/旧账号 id + 可用 Key + 免费网关地址（或空地址=预设原址）
     * 的显式保存，分叉为独立付费条目；其余原样返回。旧网关地址带
     * Key 不分叉，仍按存量账号令牌清洗，避免旧令牌复活外发。
     */
    private fun forkPaidKeyFromFreeEntry(provider: AIProviderConfig): AIProviderConfig {
        val freeEntryId = provider.id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID ||
            provider.id.trim() == LEGACY_HULI_GATEWAY_PROVIDER_ID
        if (!freeEntryId) return provider
        if (provider.effectiveApiKeys.isEmpty()) return provider
        if (provider.baseUrl.isNotBlank() && !isFreeGatewayHost(provider.baseUrl)) return provider
        return provider.copy(
            id = java.util.UUID.randomUUID().toString(),
            name = provider.name.takeIf { it.isNotBlank() && it != "免费模型" } ?: "aiapi 付费",
            baseUrl = provider.baseUrl.ifBlank { FREE_PROVIDER_BASE_URL },
            vendorProfileId = null
        )
    }
    private suspend fun saveProviderLocked(provider: AIProviderConfig): Unit = withContext(Dispatchers.IO) {
        // 用户往内置免费/旧账号条目里填付费 Key（aiapi 同址双通道）：
        // 这两个 id 在清洗/备份/启动清理里都按免费或存量条目处理，Key
        // 会被清掉、更新后要重新填。显式保存时分叉为新的付费条目
        // （新 id、档案转自定义），免费条目原样保留，两条并存。
        val forked = forkPaidKeyFromFreeEntry(provider)
        // 先清洗再落库与同步限流：免费条目传 0/256 也只会写入压过的并发，
        // 权威上限不能再用未清洗的原始值（此前 updateLimit 原样写入绕过并发 2）。
        val cleaned = forked.sanitized()
        agentDatabase.withTransaction {
            val current = aiProviderDao.getProviderById(cleaned.id)
            val sortOrder = current?.sortOrder ?: (aiProviderDao.getMaxSortOrder() + 1)
            FileLogger.i(TAG, "保存提供商 id=${cleaned.id} name=${cleaned.name} sortOrder=$sortOrder")
            aiProviderDao.insertProvider(cleaned.copy(sortOrder = sortOrder).toEntity(current))
            // 分叉付费条目后，原免费/旧账号行重置为空 Key 免费预设：
            // 免费入口保留，付费 Key 只在新条目一份，不留双份。
            if (forked.id != provider.id) {
                val original = aiProviderDao.getProviderById(provider.id)
                if (original != null) {
                    aiProviderDao.insertProvider(
                        builtinFreeProvider()
                            .copy(id = provider.id, sortOrder = original.sortOrder)
                            .toEntity(original)
                    )
                }
            }
        }
        // 保存内置条目即恢复存在：清掉未落库时的停用/删除标记。
        if (cleaned.id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID) setBuiltinState(null)
        // 并发上限调高立即放行排队请求，不等当前请求结束。
        requestConcurrencyLimiter.updateLimit(cleaned.id, cleaned.effectiveMaxConcurrentRequests())
        syncFreeGateLimit()
    }

    /**
     * 免费共享 gate 的权威上限按库里全部免费条目取最小生效值同步：
     * 多条免费条目共用一份并发，任一条调低都生效；库里没有免费条目时
     * 内置注入条目仍在，gate 上限保持免费默认值，不被旧值污染。
     */
    private suspend fun syncFreeGateLimit() {
        val freeLimits = aiProviderDao.getAllProvidersOnce()
            .map { it.toDomainModel() }
            .filter { it.concurrencyGateId() == FreeModelDailyQuota.BUILTIN_PROVIDER_ID }
            .map { it.effectiveMaxConcurrentRequests() }
        requestConcurrencyLimiter.updateLimit(
            FreeModelDailyQuota.BUILTIN_PROVIDER_ID,
            freeLimits.minOrNull() ?: FREE_PROVIDER_MAX_CONCURRENT_REQUESTS
        )
    }

    /**
     * 库里已无免费条目时退役共享 gate：在途请求继续用旧 gate 到结束，
     * 同 id 重建的新请求建新 gate，不被旧在途计数约束。随后
     * [syncFreeGateLimit] 只恢复权威上限，不复活旧 gate。
     */
    private suspend fun retireFreeGateIfNoEntries() {
        val hasFree = aiProviderDao.getAllProvidersOnce()
            .any {
                it.toDomainModel().concurrencyGateId() ==
                    FreeModelDailyQuota.BUILTIN_PROVIDER_ID
            }
        if (!hasFree) {
            requestConcurrencyLimiter.removeLimit(FreeModelDailyQuota.BUILTIN_PROVIDER_ID)
        }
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
        withContext(Dispatchers.IO) {
            FileLogger.i(TAG, "删除提供商 id=$id")
            aiProviderDao.deleteProvider(id)
            // 内置条目删除持久化：未落库/已落库都一样，删后不再注入，
            // appControl 删除回读为空、报成功，不再先清引用后报错。
            if (id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID) {
                setBuiltinState(BUILTIN_STATE_DELETED)
            }
            // 清权威并发上限并退役旧 gate：同 id 重建不继承旧上限/旧在途计数。
            // 免费共享 gate 不随单条删除清掉——其余免费条目/内置条目还在用，
            // 按剩余条目重新同步上限。
            if (id != FreeModelDailyQuota.BUILTIN_PROVIDER_ID) {
                requestConcurrencyLimiter.removeLimit(id)
            }
            retireFreeGateIfNoEntries()
            syncFreeGateLimit()
        }
    }

    /** 批量删除：单事务提交，任一条失败整体回滚，避免删一半留下脏列表。 */
    override suspend fun deleteProviders(ids: Collection<String>): Unit =
        saveMutex.withLock {
            withContext(Dispatchers.IO) {
                if (ids.isEmpty()) return@withContext
                FileLogger.i(TAG, "批量删除提供商 ${ids.size} 个: ${ids.joinToString()}")
                agentDatabase.withTransaction { aiProviderDao.deleteProviders(ids) }
                if (FreeModelDailyQuota.BUILTIN_PROVIDER_ID in ids) {
                    setBuiltinState(BUILTIN_STATE_DELETED)
                }
                requestConcurrencyLimiter.removeLimits(
                    ids.filter { it != FreeModelDailyQuota.BUILTIN_PROVIDER_ID }
                )
                retireFreeGateIfNoEntries()
                syncFreeGateLimit()
            }
        }

    override suspend fun setProvidersEnabled(ids: Collection<String>, isEnabled: Boolean): Unit =
        saveMutex.withLock {
            withContext(Dispatchers.IO) {
                if (ids.isEmpty()) return@withContext
                FileLogger.i(TAG, "批量设置提供商状态 ${ids.size} 个 isEnabled=$isEnabled")
                agentDatabase.withTransaction { aiProviderDao.setProvidersEnabled(ids, isEnabled) }
                // 内置条目未落库时 DAO 更新不到行，停用/启用走持久化标记。
                if (FreeModelDailyQuota.BUILTIN_PROVIDER_ID in ids &&
                    aiProviderDao.getProviderById(FreeModelDailyQuota.BUILTIN_PROVIDER_ID) == null &&
                    builtinState() != BUILTIN_STATE_DELETED
                ) {
                    setBuiltinState(if (isEnabled) null else BUILTIN_STATE_DISABLED)
                }
            }
        }

    override suspend fun setSelectedModel(id: String, model: String) {
        FileLogger.i(TAG, "切换模型 provider=$id model=$model")
        if (!materializeBuiltinIfNeeded(id)) return
        aiProviderDao.setSelectedModel(id, model)
    }

    override suspend fun setProviderApiKey(id: String, apiKey: String): Unit =
        saveMutex.withLock {
            FileLogger.i(TAG, "更新提供商 API Key id=$id")
            // 往内置免费/旧账号条目直写付费 Key：与编辑页保存同口径，
            // 分叉为独立付费条目保留 Key，不再写空清掉让用户重新填。
            val freeEntryId = id.trim() == LEGACY_HULI_GATEWAY_PROVIDER_ID ||
                id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID
            if (freeEntryId && apiKey.isNotBlank()) {
                val current = aiProviderDao.getProviderById(id)?.toDomainModel()
                    ?: builtinFreeProvider().takeIf { id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID }
                if (current != null &&
                    (current.baseUrl.isBlank() || isFreeGatewayHost(current.baseUrl))
                ) {
                    saveProviderLocked(current.copy(apiKey = apiKey))
                    return@withLock
                }
            }
            if (materializeBuiltinIfNeeded(id)) {
                aiProviderDao.setProviderApiKey(
                    id,
                    if (freeEntryId) "" else KeystoreCipher.encryptString(apiKey)
                )
            }
        }

    override suspend fun updateModels(id: String, models: List<String>) {
        FileLogger.d(TAG, "更新模型列表 provider=$id 共 ${models.size} 个")
        if (!materializeBuiltinIfNeeded(id)) return
        aiProviderDao.setModels(id, encodeModels(models))
    }

    override suspend fun setProviderEnabled(id: String, isEnabled: Boolean): Unit =
        saveMutex.withLock {
            withContext(Dispatchers.IO) {
                FileLogger.i(TAG, "设置提供商状态 provider=$id isEnabled=$isEnabled")
                aiProviderDao.setProviderEnabled(id, isEnabled)
                // 内置条目未落库时停用/启用持久化到标记，不再重启后复活为启用。
                if (id == FreeModelDailyQuota.BUILTIN_PROVIDER_ID &&
                    aiProviderDao.getProviderById(id) == null &&
                    builtinState() != BUILTIN_STATE_DELETED
                ) {
                    setBuiltinState(if (isEnabled) null else BUILTIN_STATE_DISABLED)
                }
            }
        }

    /**
     * 内置条目未落库时先把注入份落库再做列更新（选中模型/Key/模型列表），
     * 否则 DAO 更新不到行、改动静默丢失。已删除或已被其它条目抑制时返回
     * false，不把已删条目写回来。调用方须已持有 [saveMutex] 或接受竞态
     * 下的整行保存语义（setSelectedModel/updateModels 既有无锁路径）。
     */
    private suspend fun materializeBuiltinIfNeeded(id: String): Boolean {
        if (id != FreeModelDailyQuota.BUILTIN_PROVIDER_ID) return true
        if (aiProviderDao.getProviderById(id) != null) return true
        if (builtinState() == BUILTIN_STATE_DELETED) return false
        if (aiProviderDao.getAllProvidersOnce()
                .any { it.toDomainModel().suppressesBuiltinFreeProvider() }
        ) {
            return false
        }
        saveProviderLocked(builtinFreeProvider())
        return true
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
            // models 列为空时保留库里默认/选中（sanitized 会把它们补回列表），
            // 不能读成空模型把默认/选中丢掉。
            defaultModel = defaultModel.takeIf { it in modelList }
                ?: modelList.firstOrNull() ?: defaultModel,
            models = modelList,
            selectedModel = selectedModel.takeIf { it in modelList }
                ?: defaultModel.takeIf { it in modelList }
                ?: modelList.firstOrNull() ?: selectedModel.ifBlank { defaultModel },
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
        // models 为空但默认/选中还在时补回列表保存，默认/选中不丢。
        val normalizedModels = models.ifEmpty {
            listOf(defaultModel, selectedModel).filter { it.isNotBlank() }.distinct()
        }
        // 清洗后为空的秘密列不得被「不可读密文保留」写回复活：免费/存量条目
        // 的 apiKey/apiKeys/请求头/脚本参数已被 sanitized 清掉，库里残留的
        // 不可读密文（旧令牌）若保留，下次密钥恢复/导出又会冒出来。
        // 真免费条目（空 Key 钉扎）与 sanitized 已清洗的免费端点条目
        // （档案 hulicode + 免费主机 + 空 Key，模型偏离钉扎时走端点清洗分支）
        // 都清秘密列：后者若只认钉扎，库里不可读的旧密文会被
        // keepUnreadable* 原样回写复活。aiapi 填 Key 的付费条目照常落库。
        val cleanedFree = isPinnedFreeProvider ||
            (vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID &&
                isFreeGatewayHost(baseUrl) &&
                apiKey.isBlank() && apiKeys.none { it.value.isNotBlank() })
        val legacyId = id.trim() == LEGACY_HULI_GATEWAY_PROVIDER_ID
        return AIProviderEntity(
            id = id,
            name = name,
            type = type.name,
            apiKey = if (cleanedFree || legacyId) ""
                else keepUnreadableSecret(current?.apiKey, apiKey)
                    ?: KeystoreCipher.encryptString(apiKey),
            multiKeyEnabled = multiKeyEnabled,
            apiKeys = if (cleanedFree || legacyId) ""
                else keepUnreadableKeys(current?.apiKeys, apiKeys)
                    ?: KeystoreCipher.encryptString(encodeProviderKeys(apiKeys)),
            keyRotationStrategy = keyRotationStrategy.name,
            keyFailoverThreshold = keyFailoverThreshold,
            keyCooldownMinutes = keyCooldownMinutes,
            keySwitchStatusCodes = keySwitchStatusCodes.joinToString(","),
            maxConcurrentRequests = maxConcurrentRequests.coerceIn(0, 1024),
            baseUrl = baseUrl,
            useFullUrl = useFullUrl,
            defaultModel = defaultModel.takeIf { it in normalizedModels }
                ?: normalizedModels.firstOrNull().orEmpty(),
            models = encodeModels(normalizedModels),
            selectedModel = selectedModel.takeIf { it in normalizedModels }
                ?: defaultModel.takeIf { it in normalizedModels }
                ?: normalizedModels.firstOrNull().orEmpty(),
            isEnabled = isEnabled,
            useResponseApi = useResponseApi,
            useResponseWebSocket = useResponseWebSocket,
            anthropicCacheBreakpoints = anthropicCacheBreakpoints,
            openaiChatCacheKey = openaiChatCacheKey,
            dashboardScriptPath = dashboardScriptPath,
            dashboardRefreshInterval = dashboardRefreshInterval,
            sortOrder = sortOrder,
            // 免费/legacy 条目清代理整组落库，不靠 sanitized 单侧清洗：
            // 库里残留代理主机/凭据不得在整行回写时原样带回。
            proxyEnabled = if (cleanedFree || legacyId) false else proxyEnabled,
            proxyType = proxyType.name,
            proxyHost = if (cleanedFree || legacyId) "" else proxyHost,
            proxyPort = if (cleanedFree || legacyId) 0 else proxyPort,
            proxyUsername = if (cleanedFree || legacyId) "" else proxyUsername,
            proxyPassword = if (cleanedFree || legacyId) ""
                else keepUnreadableSecret(current?.proxyPassword, proxyPassword)
                    ?: KeystoreCipher.encryptString(proxyPassword),
            customHeaders = if (cleanedFree || legacyId) {
                KeystoreCipher.encryptString(encodeMap(customHeaders))
            } else {
                keepUnreadableColumn(current?.customHeaders, customHeaders)
                    ?: KeystoreCipher.encryptString(encodeMap(customHeaders))
            },
            scriptParams = if (cleanedFree || legacyId) ""
                else keepUnreadableColumn(current?.scriptParams, scriptParams)
                    ?: KeystoreCipher.encryptString(encodeMap(scriptParams)),
            vendorProfileId = vendorProfileId
        )
    }
}
