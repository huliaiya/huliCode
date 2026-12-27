package com.hulicode.feature.agent.data.provider

import com.hulicode.feature.agent.data.remote.anthropic.AnthropicApi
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
import com.hulicode.feature.agent.domain.provider.isKeySwitchFailure
import com.hulicode.feature.agent.domain.provider.isRateLimitError
import com.hulicode.feature.agent.domain.provider.toReasoningCapability
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderProfiles
import com.hulicode.feature.agent.domain.provider.model.ProviderThinkingStyle
import com.hulicode.feature.agent.domain.provider.model.ProviderType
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
    private val loopPreferences: ReasoningLoopPreferences = ReasoningLoopPreferences.Default
) : ProviderFactory {

    override suspend fun create(config: AIProviderConfig, scopeId: String?): AIProvider {
        val profile = ProviderProfiles.byId(config.vendorProfileId)
        val resolved = if (profile != null && config.baseUrl.isBlank()) {
            config.copy(baseUrl = profile.baseUrl)
        } else {
            config
        }
        val provider: AIProvider = when (resolved.type) {
            ProviderType.ANTHROPIC -> AnthropicAdapter(anthropicApi).also {
                it.cacheBreakpointsEnabled = resolved.anthropicCacheBreakpoints
            }
            ProviderType.GEMINI -> GeminiAdapter(geminiApi)
            else -> OpenAIAdapter(openAIApi, okHttpClient, webSocketClient).also {
                it.chatCacheKeyEnabled = resolved.openaiChatCacheKey
                it.thinkingStyle = profile?.thinkingStyle ?: ProviderThinkingStyle.NONE
            }
        }
        // 多 Key 模式下由轮换器决定本次用哪个 Key 条目（同一作用域内粘住，Key 不可用时切下一个并重发）。
        val activeKeys = resolved.effectiveApiKeys
        val activeEntry = if (activeKeys.isEmpty()) {
            // 本地免鉴权运行时（Ollama / LM Studio）允许空 Key；其余提供商区分「未填写」与「全部冷却」。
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
        val keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? =
            if (activeKeys.size > 1) {
                { error, failedKeyId, triedKeyIds ->
                    if (!error.isKeySwitchFailure(resolved.effectiveKeySwitchStatusCodes)) {
                        null
                    } else {
                        val switched = keyRotator.reportFailure(resolved.id, scopeId, failedKeyId, triedKeyIds)
                        if (switched == null) {
                            val balanceExhausted = error.isBalanceOrQuotaError()
                            if (isRateLimitError(error) || balanceExhausted) {
                                // 全部 Key 均限流或均余额不足：不是终态。携带重开的轮换起点抛出，
                                // 由 switchKeyOnFailure 应用后交回 RetryPolicy 的退避预算——
                                // Retry-After 优先，限流缺省指数退避、余额缺省至少 5 秒翻倍封顶
                                // 60 秒，等待后从轮换起点重新轮起（余额可能恢复/额度可能刷新），
                                // 重试轮数受 maxNetworkRetries 约束。普通 403 权限拒绝不在此列，
                                // 仍走下方全部失败终错。
                                val restartEntry = keyRotator.beginRateLimitRetry(
                                    resolved.id,
                                    scopeId,
                                    generalSettingsRepository.maxNetworkRetries()
                                )
                                throw KeysRateLimitedException(
                                    if (balanceExhausted) {
                                        "「${resolved.name}」的 ${activeKeys.size} 个 Key 均余额不足"
                                    } else {
                                        "「${resolved.name}」的 ${activeKeys.size} 个 Key 均限流"
                                    },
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
                            throw AllKeysFailedException(
                                "「${resolved.name}」的 ${activeKeys.size} 个 Key 均失败：${error.message ?: error.javaClass.simpleName}",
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
        provider.maxConcurrentRequests = resolved.maxConcurrentRequests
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
        val loopSettings = runCatching { loopPreferences.reasoningLoopSettings() }
            .getOrDefault(ReasoningLoopSettings())
        provider.repetitionPenalty = RepetitionPenalty(
            frequencyPenalty = loopSettings.frequencyPenalty,
            presencePenalty = loopSettings.presencePenalty
        )
        return provider
    }
}
