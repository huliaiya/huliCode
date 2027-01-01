package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.hulicode.feature.agent.domain.run.runCatchingCancellable
import com.hulicode.feature.agent.data.remote.gemini.GeminiApi
import com.hulicode.feature.agent.data.remote.openai.OpenAIApi
import com.hulicode.feature.agent.domain.preferences.AgentRuntimeSettings
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopPreferences
import com.hulicode.feature.agent.domain.preferences.ReasoningLoopSettings
import com.hulicode.feature.agent.domain.provider.AIProvider
import com.hulicode.feature.agent.domain.provider.AllKeysFailedException
import com.hulicode.feature.agent.domain.provider.KeySwitchOutcome
import com.hulicode.feature.agent.domain.provider.KeysRateLimitedException
import com.hulicode.feature.agent.domain.provider.ModelMetadataSource
import com.hulicode.feature.agent.domain.provider.ProviderFactory
import com.hulicode.feature.agent.domain.provider.ProviderKeyRotator
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.RepetitionPenalty
import com.hulicode.feature.agent.domain.provider.fixedTemperature
import com.hulicode.feature.agent.domain.provider.isBalanceOrQuotaError
import com.hulicode.feature.agent.domain.provider.isForbidden403Error
import com.hulicode.feature.agent.domain.provider.isKeySwitchFailure
import com.hulicode.feature.agent.domain.provider.isRateLimitError
import com.hulicode.feature.agent.domain.provider.toReasoningCapability
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderProfiles
import com.hulicode.feature.agent.domain.provider.model.ProviderThinkingStyle
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.concurrencyGateId
import com.hulicode.feature.agent.domain.provider.model.effectiveMaxConcurrentRequests
import com.hulicode.feature.agent.domain.provider.model.sanitized
import javax.inject.Inject
import javax.inject.Singleton
import javax.inject.Named
import okhttp3.OkHttpClient
/**
 * 按提供商配置装配一个新的 [AIProvider] 实例。
 *
 * 调用方传入 [scopeId] 作为 Key 粘性与 AI 日志的上下文：主会话用会话 id，
 * 插件模型句柄用插件/句柄作用域。每次调用都创建独立实例，不复用主对话的 Provider。
 */
@Singleton
class ProviderInstanceFactory @Inject constructor(
    private val openAIApi: OpenAIApi,
    private val okHttpClient: OkHttpClient,
    @Named("OpenAIResponsesWebSocket") private val webSocketClient: OkHttpClient,
    private val anthropicApi: AnthropicApi,
    private val geminiApi: GeminiApi,
    private val keyRotator: ProviderKeyRotator,
    private val modelMetadataService: ModelMetadataSource,
    private val generalSettingsRepository: AgentRuntimeSettings,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter,
    private val loopPreferences: ReasoningLoopPreferences = ReasoningLoopPreferences.Default,
    private val freeModelQuota: FreeModelDailyQuota
) : ProviderFactory {

    override suspend fun create(config: AIProviderConfig, scopeId: String?): AIProvider {
        // 装配前统一清洗：存量账号供应商改写为免费预设、免费通道钉扎归一化
        // （剥离鉴权头、并发收敛），直传的未清洗配置也绕不过。
        val cleaned = config.sanitized()
        val profile = ProviderProfiles.byId(cleaned.vendorProfileId)
        val resolved = if (profile != null && cleaned.baseUrl.isBlank()) {
            cleaned.copy(baseUrl = profile.baseUrl)
        } else {
            cleaned
        }
        val provider: AIProvider = when (resolved.type) {
            ProviderType.ANTHROPIC -> AnthropicAdapter(anthropicApi).also {
                it.cacheBreakpointsEnabled = resolved.anthropicCacheBreakpoints
            }
            ProviderType.GEMINI -> GeminiAdapter(geminiApi)
            else -> OpenAIAdapter(openAIApi, okHttpClient, webSocketClient).also {
                it.chatCacheKeyEnabled = resolved.openaiChatCacheKey
                it.freeModelQuota = freeModelQuota
                it.thinkingStyle = profile?.thinkingStyle ?: ProviderThinkingStyle.NONE
            }
        }
        // 多 Key 模式下由轮换器决定本次用哪个 Key 条目（同一作用域内粘住，Key 不可用时切下一个并重发）。
        val activeKeys = resolved.effectiveApiKeys
        val activeEntry = if (activeKeys.isEmpty()) {
            // 本地免鉴权运行时与钉扎免费通道允许空 Key；其余提供商区分「未填写」与「全部冷却」。
            if (!resolved.hasUsableApiKey) throw IllegalStateException("「${resolved.name}」未填写 API Key")
            ProviderKey(value = "")
        } else {
            keyRotator.activeKey(resolved, scopeId)
                ?: throw IllegalStateException("「${resolved.name}」的 Key 均在冷却中，请稍后重试")
        }
        provider.apiKey = activeEntry.value
        provider.keyEntry = activeEntry
        // Key 条目可选带自己的 Base URL（不同 Key 走不同中转），没填就回落到提供商主地址。
        provider.baseUrl = resolved.effectiveBaseUrl(activeEntry)
        // 只有真正的多 Key 才需要自动切换：单 Key 冷却后没有可切换目标，只会把用户锁死一段时间。
        // 每把 Key 的失败类型按请求轮次记录：耗尽时看全部已试 Key 的类型汇总，
        // 不能只看最后一把——一把鉴权失败、一把余额不足是混合失败，不能误判
        // 「全部余额不足」去退避重开轮换。
        val failureTracker = KeyFailureTracker()
        val keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? =
            if (activeKeys.size > 1) {
                { error, failedKeyId, triedKeyIds ->
                    if (!error.isKeySwitchFailure(resolved.effectiveKeySwitchStatusCodes)) {
                        null
                    } else {
                        val failures = failureTracker.record(
                            triedKeyIds,
                            failedKeyId,
                            classifyKeyFailure(error)
                        )
                        val switched = keyRotator.reportFailure(resolved.id, scopeId, failedKeyId, triedKeyIds)
                        if (switched == null) {
                            val summary = summarizeKeyFailures(failures, activeKeys.size)
                            if (summary.retryableExhausted) {
                                // 已试 Key 均限流/余额不足/普通 403（无鉴权等确定性失败）：
                                // 不是终态。携带重开的轮换起点抛出，由 switchKeyOnFailure
                                // 应用后交回 RetryPolicy 的退避预算——Retry-After 优先，
                                // 限流与普通 403 缺省指数退避（公益站/WAF/网关 403 常是
                                // 瞬时限流/风控/线路拒绝）、余额缺省至少 5 秒翻倍封顶
                                // 60 秒，等待后从轮换起点重新轮起（余额可能恢复/额度
                                // 可能刷新/风控窗口可能过去），重试轮数受
                                // maxNetworkRetries 约束（用户填多少就是多少，不封顶）。
                                // 混合了鉴权等确定性失败时走下方全部失败终错。
                                val restartEntry = keyRotator.beginRateLimitRetry(
                                    resolved.id,
                                    scopeId,
                                    generalSettingsRepository.maxNetworkRetries()
                                )
                                throw KeysRateLimitedException(
                                    keyFailureExhaustedMessage(resolved.name, summary),
                                    error,
                                    restart = restartEntry?.let { entry ->
                                        KeySwitchOutcome(
                                            newEntry = entry,
                                            newBaseUrl = resolved.effectiveBaseUrl(entry),
                                            newIndex = activeKeys.indexOfFirst { it.id == entry.id } + 1,
                                            total = activeKeys.size
                                        )
                                    }
                                )
                            }
                            failureTracker.forget(triedKeyIds)
                            throw AllKeysFailedException(
                                "「${resolved.name}」的 Key 均失败" +
                                    "（${summary.describe()}）：${error.message ?: error.javaClass.simpleName}",
                                error
                            )
                        }
                        KeySwitchOutcome(
                            newEntry = switched.newEntry,
                            newBaseUrl = resolved.effectiveBaseUrl(switched.newEntry),
                            newIndex = switched.newIndex,
                            total = switched.total
                        )
                    }
                }
            } else {
                null
            }
        provider.keySwitcher = keySwitcher
        provider.model = resolved.effectiveModel
        provider.useFullUrl = resolved.useFullUrl
        provider.useResponseApi = resolved.useResponseApi
        if (provider is OpenAIAdapter) {
            provider.useResponseWebSocket = resolved.useResponseApi && resolved.useResponseWebSocket
        }
        provider.providerId = resolved.id
        provider.requestConcurrencyLimiter = requestConcurrencyLimiter
        // 免费条目共用共享 gate 且并发压到上限（多条目共用一份并发 2）；
        // 其余供应商按自身 id 与配置值。
        provider.concurrencyGateId = resolved.concurrencyGateId()
        provider.maxConcurrentRequests = resolved.effectiveMaxConcurrentRequests()
        provider.logSessionId = scopeId
        provider.customHeaders = resolved.customHeaders
        val metadata = modelMetadataService.resolve(resolved.id, resolved.type, resolved.effectiveModel)
        // 模型元数据的输出上限（models.dev limit.output）：不传时 Anthropic 会把输出卡在 adapter 兜底值上。
        provider.maxOutputTokens = metadata.outputTokens
        provider.reasoningCapability = metadata.toReasoningCapability()
        // 元数据说不接受自定义温度就不发该字段（kimi-k3、gpt-5 系带了直接 400）；允许的只发官方固定值。
        provider.temperature = if (metadata.supportsCustomTemperature) fixedTemperature(resolved.effectiveModel) else null
        provider.firstByteTimeoutMs = generalSettingsRepository.firstByteTimeoutMs()
        provider.streamIdleTimeoutMs = generalSettingsRepository.streamIdleTimeoutMs()
        provider.maxNetworkRetries = generalSettingsRepository.maxNetworkRetries()
        provider.retryBackoff = generalSettingsRepository.retryBackoff()
        val loopSettings = runCatchingCancellable { loopPreferences.reasoningLoopSettings() }
            .getOrDefault(ReasoningLoopSettings())
        provider.repetitionPenalty = RepetitionPenalty(
            frequencyPenalty = loopSettings.frequencyPenalty,
            presencePenalty = loopSettings.presencePenalty
        )
        return provider
    }
}

/** 单把 Key 的失败类型：余额/额度、限流、普通 403、其它（鉴权等确定性失败）。 */
internal enum class KeyFailureKind { BALANCE, RATE_LIMIT, FORBIDDEN, OTHER }

/**
 * 分类一次 Key 失败：余额优先于限流（429 insufficient_quota 两者都沾，按余额退避），
 * 限流优先于普通 403（带限流文案的 403 按限流退避，两者退避口径相同）；
 * 流内明确权限码不算普通 403，仍归其它快速失败。
 */
internal fun classifyKeyFailure(error: Throwable): KeyFailureKind = when {
    error.isBalanceOrQuotaError() -> KeyFailureKind.BALANCE
    isRateLimitError(error) -> KeyFailureKind.RATE_LIMIT
    error.isForbidden403Error() -> KeyFailureKind.FORBIDDEN
    else -> KeyFailureKind.OTHER
}

/**
 * 按请求轮次记录每把 Key 的失败类型。轮次以 triedKeyIds 集合的身份区分
 * （同一请求重试/切换传的是同一个集合对象，新请求是新集合），弱引用持有，
 * 请求结束后条目自动可回收；并发请求互不串扰。
 */
internal class KeyFailureTracker {
    private class Round(
        val triedKeyIds: java.lang.ref.WeakReference<Set<String>>,
        val failures: MutableMap<String, KeyFailureKind> = mutableMapOf()
    )

    private val rounds = mutableListOf<Round>()

    @Synchronized
    fun record(
        triedKeyIds: Set<String>,
        failedKeyId: String,
        kind: KeyFailureKind
    ): Map<String, KeyFailureKind> {
        rounds.removeAll { it.triedKeyIds.get() == null }
        val round = rounds.firstOrNull { it.triedKeyIds.get() === triedKeyIds }
            ?: Round(java.lang.ref.WeakReference(triedKeyIds)).also { rounds += it }
        round.failures[failedKeyId] = kind
        return round.failures.toMap()
    }

    @Synchronized
    fun forget(triedKeyIds: Set<String>) {
        rounds.removeAll { it.triedKeyIds.get() == null || it.triedKeyIds.get() === triedKeyIds }
    }
}

/** 一轮多 Key 失败的类型汇总。 */
internal data class KeyFailureSummary(
    val totalKeys: Int,
    val balance: Int,
    val rateLimit: Int,
    val forbidden: Int,
    val other: Int
) {
    val recorded: Int get() = balance + rateLimit + forbidden + other

    /** 已试 Key 全是余额/限流/普通 403（无确定性失败）：耗尽后可退避重开轮换。 */
    val retryableExhausted: Boolean get() = recorded > 0 && other == 0

    /** 全部 Key 都已试且全是余额不足：只有这时才能说「均余额不足」。 */
    val allBalance: Boolean get() = recorded >= totalKeys && balance == recorded

    /** 全部 Key 都已试且全是限流。 */
    val allRateLimit: Boolean get() = recorded >= totalKeys && rateLimit == recorded

    /** 全部 Key 都已试且全是普通 403。 */
    val allForbidden: Boolean get() = recorded >= totalKeys && forbidden == recorded

    fun describe(): String =
        "余额不足 $balance、限流 $rateLimit、403 拒绝 $forbidden、其他失败 $other"
}

internal fun summarizeKeyFailures(
    failures: Map<String, KeyFailureKind>,
    totalKeys: Int
): KeyFailureSummary = KeyFailureSummary(
    totalKeys = totalKeys,
    balance = failures.values.count { it == KeyFailureKind.BALANCE },
    rateLimit = failures.values.count { it == KeyFailureKind.RATE_LIMIT },
    forbidden = failures.values.count { it == KeyFailureKind.FORBIDDEN },
    other = failures.values.count { it == KeyFailureKind.OTHER }
)

/** 耗尽文案：只有全部 Key 都试过且类型一致时才说「均…」，混合/未试完如实描述。 */
internal fun keyFailureExhaustedMessage(providerName: String, summary: KeyFailureSummary): String =
    when {
        summary.allBalance -> "「$providerName」的 ${summary.totalKeys} 个 Key 均余额不足"
        summary.allRateLimit -> "「$providerName」的 ${summary.totalKeys} 个 Key 均限流"
        summary.allForbidden -> "「$providerName」的 ${summary.totalKeys} 个 Key 均返回 403"
        summary.recorded >= summary.totalKeys ->
            "「$providerName」的 ${summary.totalKeys} 个 Key 均余额不足、限流或返回 403（${summary.describe()}）"
        else ->
            "「$providerName」的可用 Key 均余额不足、限流或返回 403（${summary.describe()}，其余 Key 冷却中）"
    }
