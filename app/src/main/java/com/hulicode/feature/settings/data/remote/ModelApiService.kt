package com.hulicode.feature.settings.data.remote

import android.content.Context
import com.hulicode.R
import com.hulicode.core.util.rethrowIfFatalOrCancellation
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.core.util.toUserMessage
import com.hulicode.feature.agent.domain.provider.joinUrl
import com.hulicode.feature.agent.domain.provider.model.ModelMetadata
import com.hulicode.feature.agent.domain.provider.model.ModelTestResult
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.data.provider.FREE_MODEL_RATE_LIMIT_MESSAGE
import com.hulicode.feature.agent.data.provider.FreeModelDailyQuota
import com.hulicode.feature.agent.domain.provider.model.FREE_PROVIDER_BASE_URL
import com.hulicode.feature.agent.domain.provider.model.hasAuthHeader
import com.hulicode.feature.agent.domain.provider.model.isFreeGatewayHost
import com.hulicode.feature.agent.domain.provider.model.isLegacyHuliGatewayHost
import com.hulicode.feature.agent.domain.provider.model.isKeylessLocalProvider
import com.hulicode.feature.agent.domain.provider.model.isPinnedFreeEndpoint
import com.hulicode.feature.agent.domain.provider.model.stripAuthHeaders
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/** 网络类失败重试前的退避时长：跨过 libcore 解析失败缓存的有效期，否则重试必然复现同一失败。 */
private const val NETWORK_RETRY_BACKOFF_MS = 3_000L

/** 模型列表响应上限：baseUrl 用户可自定义，异常上游整包读入会撑爆堆（此前 body.string() 无界）。 */
internal const val MAX_MODELS_BODY_BYTES = 16L * 1024 * 1024

/** 模型测试响应只作调试展示，读前缀即可。 */
internal const val MAX_TEST_BODY_BYTES = 1024L * 1024

/** 模型条目上限与单个 id 长度上限，防海量条目撑爆列表与元数据表。 */
internal const val MAX_MODELS = 4096
internal const val MAX_MODEL_ID_CHARS = 512

/** 调试信息里保留的响应体前缀长度，避免整包常驻 UI 状态。 */
private const val MAX_DEBUG_BODY_CHARS = 64 * 1024

/**
 * 有界读响应体：超过 [maxBytes] 抛错（[failOnOverflow]=true，模型列表解析需要完整包）；
 * 否则只保留前缀并排空剩余（测试响应只作展示，截断不影响成功判定）。
 */
internal fun readBodyBounded(
    body: okhttp3.ResponseBody?,
    maxBytes: Long,
    failOnOverflow: Boolean
): String {
    val source = body?.source() ?: return ""
    val buffer = okio.Buffer()
    while (true) {
        val read = source.read(buffer, 8192)
        if (read == -1L) break
        if (buffer.size > maxBytes) {
            if (failOnOverflow) {
                throw IllegalStateException("响应体超过 ${maxBytes / 1024 / 1024}MB 上限，已中断")
            }
            // 保留前缀、丢弃其余并停止读取（关闭响应由调用方 use 负责）。
            val prefix = buffer.readUtf8(maxBytes)
            return prefix
        }
    }
    return buffer.readUtf8()
}

/** 拉取模型列表的结果，包含解析出的模型列表、API 返回的上下文窗口元数据及调试信息。 */
data class FetchModelsResult(
    val models: List<String>,
    val debugInfo: ModelTestResult,
    /** API 响应中解析出的上下文窗口元数据（context_length / max_output_tokens 等），catalog 未命中时兜底。 */
    val apiMetadata: Map<String, ModelMetadata> = emptyMap()
)

/** 拉取模型异常，附带调试信息。 */
class FetchModelsException(
    override val message: String,
    val debugInfo: ModelTestResult?
) : RuntimeException(message)

/**
 * 直接通过 OkHttp 调用提供商的 REST 接口来拉取模型列表与测试连通性，
 * 复用全局 OkHttpClient，独立于聊天用的 Retrofit 适配器。
 */
@Singleton
class ModelApiService @Inject constructor(
    private val client: OkHttpClient,
    @param:ApplicationContext private val context: Context,
    private val freeModelQuota: FreeModelDailyQuota
) {
    private val json = Json { ignoreUnknownKeys = true }

    /** 拉取提供商可用模型列表（OpenAI 兼容 / Anthropic 均为 GET /v1/models，Gemini 为 GET /v1beta/models）。 */
    suspend fun fetchModels(
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean = false,
        customHeaders: Map<String, String> = emptyMap(),
        vendorProfileId: String? = null,
        model: String = ""
    ): Result<FetchModelsResult> = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        runCatchingNonFatal {
            // 空 Key 只放行本地运行时与钉扎免费通道（档案+精确同源+模型锁定）。
            val pinnedFree = isPinnedFreeEndpoint(vendorProfileId, type, baseUrl, model, useFullUrl, apiKey)
            if (apiKey.isBlank() && !pinnedFree && !isKeylessLocalProvider(baseUrl)) {
                error(context.getString(R.string.provider_api_key_required))
            }
            // 旧网关主机一律不发请求：存量令牌不得再外发到已删除网关。
            check(!isLegacyHuliGatewayHost(baseUrl)) { "该供应商地址已停用" }
            // 免费网关主机（含 userinfo/查询变体）不带 Key、不带鉴权头，
            // 地址收敛到预设原址，URL 内嵌令牌不随请求出去。
            // aiapi 双通道：空 Key 才按免费通道收敛地址/剥鉴权头；
            // 填 Key（SVIP）走付费通道，Key 与鉴权头原样发送、可调更多模型。
            val freeHost = isFreeGatewayHost(baseUrl) && apiKey.isBlank() && !hasAuthHeader(customHeaders)
            @Suppress("NAME_SHADOWING") val baseUrl = if (freeHost) FREE_PROVIDER_BASE_URL else baseUrl
            val effectiveHeaders = if (freeHost || pinnedFree) {
                stripAuthHeaders(customHeaders)
            } else {
                customHeaders
            }

            val modelsPath = if (type == ProviderType.GEMINI) "v1beta/models" else "v1/models"
            val url = if (useFullUrl && !freeHost) baseUrl else joinUrl(baseUrl, modelsPath)
            capturedUrl = url
            val request = Request.Builder()
                .url(url)
                .applyAuth(apiKey, type)
                .applyCustomHeaders(effectiveHeaders)
                .get()
                .build()

            val reqHeadersMap = request.headers.names().associateWith { name ->
                redactHeader(name, request.header(name).orEmpty())
            }
            capturedHeaders = reqHeadersMap

            client.newCall(request).execute().use { response ->
                val latency = (System.nanoTime() - start) / 1_000_000
                val body = readBodyBounded(response.body, MAX_MODELS_BODY_BYTES, failOnOverflow = true)
                val respHeadersMap = response.headers.names().associateWith { redactHeader(it, response.header(it).orEmpty()) }

                if (!response.isSuccessful) {
                    val debug = ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = "HTTP ${response.code}: ${redactBody(body, apiKey).take(160)}",
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = "",
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS),
                        errorDetail = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS)
                    )
                    throw FetchModelsException(
                        if (pinnedFree && response.code == 429) FREE_MODEL_RATE_LIMIT_MESSAGE
                        else "HTTP ${response.code}: ${redactBody(body, apiKey).take(200)}",
                        debug
                    )
                }

                val rootEl = json.parseToJsonElement(body)
                val jsonObj = rootEl as? JsonObject ?: JsonObject(mapOf("data" to rootEl))
                // OpenAI 风格是顶层 `data`；智谱 BigModel 等返回顶层 `models`（条目 id 在 `slug`）。
                val data = (jsonObj["data"] as? JsonArray) ?: (jsonObj["models"] as? JsonArray) ?: run {
                    val debug = ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = context.getString(R.string.provider_fetch_missing_fields),
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = "",
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS),
                        errorDetail = context.getString(R.string.provider_fetch_missing_fields_detail, redactBody(body, apiKey))
                    )
                    throw FetchModelsException(context.getString(R.string.provider_fetch_missing_fields), debug)
                }

                if (data.size > MAX_MODELS) {
                    throw FetchModelsException("模型列表条目超过 $MAX_MODELS 上限", null)
                }
                val apiMetadata = buildApiMetadata(data, type)
                val modelList = data.mapNotNull { entry ->
                        (entry as? JsonPrimitive)?.contentOrNull?.let { return@mapNotNull it }
                        val obj = entry as? JsonObject ?: return@mapNotNull null
                        val id = if (type == ProviderType.GEMINI) {
                            obj["name"]?.jsonPrimitive?.contentOrNull
                        } else {
                            obj["id"]?.jsonPrimitive?.contentOrNull
                                ?: obj["slug"]?.jsonPrimitive?.contentOrNull
                        }
                        id
                    }
                    .map { if (type == ProviderType.GEMINI) it.removePrefix("models/") else it }
                    .filter { it.isNotBlank() && it.length <= MAX_MODEL_ID_CHARS }
                    .distinct()
                    .sorted()

                val debug = ModelTestResult(
                    success = true,
                    latencyMs = latency,
                    message = context.getString(R.string.provider_fetch_success, modelList.size, latency),
                    requestUrl = url,
                    requestHeaders = reqHeadersMap,
                    requestBody = "",
                    responseCode = response.code,
                    responseHeaders = respHeadersMap,
                    responseBody = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS)
                )
                FetchModelsResult(modelList, debug, apiMetadata)
            }
        }.recoverCatching { e ->
            e.rethrowIfFatalOrCancellation()
            if (e is FetchModelsException) {
                throw e
            }
            val latency = (System.nanoTime() - start) / 1_000_000
            val fallback = context.getString(R.string.settings_models_fetch_failed)
            val debug = ModelTestResult(
                success = false,
                latencyMs = latency,
                message = e.message ?: fallback,
                requestUrl = capturedUrl,
                requestHeaders = capturedHeaders,
                errorDetail = e.stackTraceToString()
            )
            throw FetchModelsException(e.message ?: fallback, debug)
        }
    }

    /** 从 API 响应的模型列表中提取模型配置（窗口/能力/思考档位/价格），供添加模型自动填充。 */
    private fun buildApiMetadata(data: JsonArray, type: ProviderType): Map<String, ModelMetadata> =
        parseApiModelMetadata(data, type)

    /** 发送一条极短请求验证 Key + 模型 + 端点是否可用，返回耗时。 */
    suspend fun testModel(
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean,
        useResponseApi: Boolean,
        model: String,
        customHeaders: Map<String, String> = emptyMap(),
        vendorProfileId: String? = null
    ): ModelTestResult {
        val first = testModelAttempt(baseUrl, apiKey, type, useFullUrl, useResponseApi, model, customHeaders, vendorProfileId)
        // 502/503/504 网关类错误退避后重试一次，避免把瞬时拥堵误报为模型不可用。
        if (!first.failure.isRetryableNetworkFailure() && first.result.responseCode !in setOf(502, 503, 504)) return first.result
        // libcore 会缓存解析失败（约 2 秒），立即重试只会命中原样失败，故先退避再试一次
        delay(NETWORK_RETRY_BACKOFF_MS)
        return testModelAttempt(baseUrl, apiKey, type, useFullUrl, useResponseApi, model, customHeaders, vendorProfileId).result
    }

    private suspend fun testModelAttempt(
        baseUrl: String,
        apiKey: String,
        type: ProviderType,
        useFullUrl: Boolean,
        useResponseApi: Boolean,
        model: String,
        customHeaders: Map<String, String>,
        vendorProfileId: String? = null
    ): TestAttempt = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        var capturedUrl = ""
        var capturedHeaders: Map<String, String> = emptyMap()
        var capturedBody = ""
        try {
            val pinnedFree = isPinnedFreeEndpoint(vendorProfileId, type, baseUrl, model, useFullUrl, apiKey)
            if (apiKey.isBlank() && !pinnedFree && !isKeylessLocalProvider(baseUrl)) {
                error(context.getString(R.string.provider_api_key_required))
            }
            check(!isLegacyHuliGatewayHost(baseUrl)) { "该供应商地址已停用" }
            // aiapi 双通道：空 Key 才按免费通道收敛地址/剥鉴权头；
            // 填 Key（SVIP）走付费通道，Key 与鉴权头原样发送、可调更多模型。
            val freeHost = isFreeGatewayHost(baseUrl) && apiKey.isBlank() && !hasAuthHeader(customHeaders)
            @Suppress("NAME_SHADOWING") val baseUrl = if (freeHost) FREE_PROVIDER_BASE_URL else baseUrl
            val effectiveHeaders = if (freeHost || pinnedFree) {
                stripAuthHeaders(customHeaders)
            } else {
                customHeaders
            }

            // 钉扎免费通道不走 Responses 协议：编辑页未保存的开关也不能把
            // 测连通打到 v1/responses（保存时 sanitized 同样会清掉）。
            val effectiveUseResponseApi = useResponseApi && !pinnedFree
            val (url, payload) = when (type) {
                ProviderType.ANTHROPIC -> {
                    val u = if (useFullUrl && !freeHost) baseUrl else joinUrl(baseUrl, "v1/messages")
                    u to """{"model":${model.jsonStr()},"max_tokens":8,"stream":true,"messages":[{"role":"user","content":"hi"}]}"""
                }
                ProviderType.GEMINI -> {
                    // Interactions 的请求体是 `input`（step 序列或纯字符串），必须同时切到
                    // v1beta/interactions 端点；仍打到 generateContent 会被以缺 `contents` 拒绝。
                    // 图像模型（Nano Banana 系）只支持 Interactions，无论开关是否开启都强制切。
                    if (effectiveUseResponseApi || model.endsWith("-image", ignoreCase = true)) {
                        val u = if (useFullUrl && !freeHost) baseUrl else joinUrl(baseUrl, "v1beta/interactions?alt=sse")
                        u to """{"model":${model.jsonStr()},"input":"hi","store":false}"""
                    } else {
                        val u = if (useFullUrl && !freeHost) {
                            baseUrl
                        } else {
                            val path = if (baseUrl.trimEnd('/').endsWith(model)) {
                                baseUrl.trimEnd('/') + ":streamGenerateContent?alt=sse"
                            } else {
                                joinUrl(baseUrl, "v1beta/models/$model:streamGenerateContent?alt=sse")
                            }
                            path
                        }
                        u to """{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}"""
                    }
                }
                else -> {
                    // Responses API 的请求体是 `input` 格式，必须同时切到 v1/responses 端点；
                    // 仍打到 chat/completions 会被服务端以「missing field `messages`」拒绝。
                    val path = if (effectiveUseResponseApi) "v1/responses" else "v1/chat/completions"
                    val u = if (useFullUrl && !freeHost) baseUrl else joinUrl(baseUrl, path)
                    if (effectiveUseResponseApi) {
                        u to """{"model":${model.jsonStr()},"stream":true,"input":[{"role":"user","content":"hi"}]}"""
                    } else {
                        u to """{"model":${model.jsonStr()},"max_completion_tokens":8,"stream":true,"messages":[{"role":"user","content":"hi"}]}"""
                    }
                }
            }

            val request = Request.Builder()
                .url(url)
                .applyAuth(apiKey, type)
                .applyCustomHeaders(effectiveHeaders)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            capturedUrl = url
            capturedBody = payload

            val reqHeadersMap = request.headers.names().associateWith { name ->
                redactHeader(name, request.header(name).orEmpty())
            }
            capturedHeaders = reqHeadersMap

            // 测连通是真实生成请求：实际发送时计数（重试的第二次尝试同样计），
            // 自备 Key/明文/非 443/userinfo 不计；今日用满时硬限制拦截，测试请求不发出。
            freeModelQuota.recordSend(baseUrl, model, apiKey, effectiveHeaders)
            client.newCall(request).execute().use { response ->
                val latency = (System.nanoTime() - start) / 1_000_000
                val body = readBodyBounded(response.body, MAX_TEST_BODY_BYTES, failOnOverflow = false)
                val respHeadersMap = response.headers.names().associateWith { redactHeader(it, response.header(it).orEmpty()) }

                val businessError = response.isSuccessful && (
                    body.contains("\"error\"") && (body.contains("\"message\"") || body.contains("\"code\"")) &&
                    !body.contains("\"choices\"") && !body.contains("\"candidates\"") &&
                    !body.contains("\"content\"") && !body.contains("\"output\""))
                if (response.isSuccessful && !businessError) {
                    TestAttempt(ModelTestResult(
                        success = true,
                        latencyMs = latency,
                        message = context.getString(R.string.provider_test_success, latency),
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = payload,
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS)
                    ))
                } else {
                    // 智谱 Coding Plan 目录模型（/v1/models 返回的 slug）对开放 API 无权限：
                    // 给出可操作的指引而不是干巴巴的 403 文案。
                    val denied = body.contains("model_access_denied")
                    TestAttempt(ModelTestResult(
                        success = false,
                        latencyMs = latency,
                        message = if (pinnedFree && response.code == 429) {
                            FREE_MODEL_RATE_LIMIT_MESSAGE
                        } else if (response.code == 504) {
                            context.getString(R.string.retry_error_gateway_timeout) + ": " + redactBody(body, apiKey).take(120)
                        } else if (denied) {
                            context.getString(R.string.provider_test_model_access_denied, redactBody(body, apiKey).take(120))
                        } else {
                            "HTTP ${response.code}: ${redactBody(body, apiKey).take(160)}"
                        },
                        requestUrl = url,
                        requestHeaders = reqHeadersMap,
                        requestBody = payload,
                        responseCode = response.code,
                        responseHeaders = respHeadersMap,
                        responseBody = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS),
                        errorDetail = redactBody(body, apiKey).take(MAX_DEBUG_BODY_CHARS)
                    ))
                }
            }
        } catch (e: Exception) {
            val latency = (System.nanoTime() - start) / 1_000_000
            TestAttempt(
                result = ModelTestResult(
                    success = false,
                    latencyMs = latency,
                    message = e.toUserMessage(context),
                    requestUrl = capturedUrl,
                    requestHeaders = capturedHeaders,
                    requestBody = capturedBody,
                    errorDetail = e.stackTraceToString()
                ),
                failure = e
            )
        }
    }

    private fun Throwable?.isRetryableNetworkFailure(): Boolean =
        this is java.net.UnknownHostException ||
            this is java.net.ConnectException ||
            this is java.net.SocketTimeoutException

    private data class TestAttempt(val result: ModelTestResult, val failure: Throwable? = null)

    /** 调试面板展示的请求头脱敏：除 Authorization/x-api-key 外，也要掩盖 Gemini 的 x-goog-api-key、Cookie、
     *  以及自定义头里常见的 api-key/token/secret/password 等敏感字段，避免一键复制泄露凭据。 */
    private fun redactBody(raw: String, apiKey: String): String {
        var out = if (apiKey.isNotBlank()) raw.replace(apiKey, "***") else raw
        out = out.replace(Regex("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{8,}"), "$1***")
        out = out.replace(Regex("(?i)(api[_-]?key|token|secret|password)([\"':=\\s]+)[^\"',\\s}]{4,}"), "$1$2***")
        return out
    }
    private fun redactHeader(name: String, raw: String): String {
        val lower = name.lowercase()
        val sensitive = lower == "authorization" || lower == "proxy-authorization" ||
            lower == "cookie" || lower == "set-cookie" ||
            lower.contains("api-key") || lower.contains("apikey") ||
            lower.contains("token") || lower.contains("secret") || lower.contains("password")
        return if (sensitive) {
            "***"
        } else {
            raw
        }
    }

    companion object {
    }

    private fun Request.Builder.applyAuth(apiKey: String, type: ProviderType): Request.Builder {
        if (apiKey.isBlank()) return this
        return when (type) {
            ProviderType.ANTHROPIC -> this
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
            ProviderType.GEMINI -> this
                .header("x-goog-api-key", apiKey)
            else -> this.header("Authorization", "Bearer $apiKey")
        }
    }

    private fun Request.Builder.applyCustomHeaders(customHeaders: Map<String, String>): Request.Builder =
        this.apply { customHeaders.forEach { (name, value) -> if (name.isNotBlank()) header(name, value) } }

    /** 转成安全的 JSON 字符串字面量（含引号、正确转义）。 */
    private fun String.jsonStr(): String = JsonPrimitive(this).toString()
}

/**
 * 解析供应商 /models 条目里的模型配置：上下文/输入/输出窗口、图片/工具/
 * 推理能力、思考档位与价格。兼容 OpenRouter（architecture/pricing/
 * supported_parameters/top_provider）、Gemini（inputTokenLimit 等）与
 * 通用 capabilities/supports_* 写法。只取接口明确给出的字段，缺失保持
 * null/false，由 models.dev 目录兜底，不编造窗口。
 */
internal fun parseApiModelMetadata(data: JsonArray, type: ProviderType): Map<String, ModelMetadata> {
    fun JsonObject.intOf(vararg keys: String): Int? {
        for (key in keys) {
            val raw = (this[key] as? JsonPrimitive)?.contentOrNull ?: continue
            raw.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
            raw.toDoubleOrNull()?.takeIf { it > 0 }?.let { return it.toInt() }
        }
        return null
    }
    fun JsonObject.doubleOf(vararg keys: String): Double? {
        for (key in keys) {
            val raw = (this[key] as? JsonPrimitive)?.contentOrNull ?: continue
            raw.toDoubleOrNull()?.takeIf { it >= 0 }?.let { return it }
        }
        return null
    }
    fun JsonObject.boolOf(vararg keys: String): Boolean {
        for (key in keys) {
            val prim = this[key] as? JsonPrimitive ?: continue
            if (prim.contentOrNull?.lowercase() in setOf("true", "1", "yes")) return true
        }
        return false
    }
    fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { v -> v.isNotEmpty() }
        }.orEmpty()
    fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    val result = linkedMapOf<String, ModelMetadata>()
    for (element in data) {
        val obj = element as? JsonObject ?: continue
        val id = if (type == ProviderType.GEMINI) {
            obj["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/")
        } else {
            obj["id"]?.jsonPrimitive?.contentOrNull
                ?: obj["slug"]?.jsonPrimitive?.contentOrNull
        } ?: continue
        if (id.isBlank() || id.length > MAX_MODEL_ID_CHARS) continue

        val architecture = obj.obj("architecture")
        val topProvider = obj.obj("top_provider")
        val capabilities = obj.obj("capabilities")
        val pricing = obj.obj("pricing")
        val reasoningObj = obj.obj("reasoning")

        val contextTokens = obj.intOf("context_length", "context_window", "contextLength", "max_context_tokens")
            ?: topProvider?.intOf("context_length", "context_window")
            ?: obj.intOf("inputTokenLimit")?.let { input ->
                obj.intOf("outputTokenLimit")?.let { output -> input + output } ?: input
            }
        val inputTokens = obj.intOf("max_input_tokens", "inputTokenLimit", "max_prompt_tokens")
        val outputTokens = obj.intOf(
            "max_output_tokens", "max_completion_tokens", "outputTokenLimit", "max_tokens"
        ) ?: topProvider?.intOf("max_completion_tokens", "max_output_tokens")

        val inputModalities = architecture?.stringList("input_modalities").orEmpty() +
            obj.stringList("input_modalities")
        val outputModalities = architecture?.stringList("output_modalities").orEmpty() +
            obj.stringList("output_modalities")
        val modality = (architecture?.get("modality") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val supportedParams = obj.stringList("supported_parameters").map { it.lowercase() }.toSet()

        val supportsVision = inputModalities.any { it.equals("image", true) } ||
            modality.substringBefore("->").contains("image", ignoreCase = true) ||
            obj.boolOf("supports_vision", "vision", "supports_image_input") ||
            capabilities?.boolOf("vision", "image_input", "supports_vision") == true
        val supportsImageOutput = outputModalities.any { it.equals("image", true) } ||
            modality.substringAfter("->", "").contains("image", ignoreCase = true) ||
            obj.boolOf("supports_image_output", "image_output") ||
            capabilities?.boolOf("image_output", "supports_image_output") == true
        val supportsTools = supportedParams.any { it in setOf("tools", "tool_choice", "function_calling") } ||
            obj.boolOf("supports_tools", "supports_tool_calling", "tool_calling", "function_calling") ||
            capabilities?.boolOf("tools", "tool_calling", "function_calling", "supports_tools") == true
        val reasoningLevels = (
            reasoningObj?.stringList("efforts").orEmpty() +
                reasoningObj?.stringList("levels").orEmpty() +
                reasoningObj?.stringList("supported_efforts").orEmpty() +
                obj.stringList("reasoning_efforts") +
                obj.stringList("reasoning_levels")
            ).map { it.lowercase() }.distinct().takeIf { it.isNotEmpty() }
        val supportsReasoning = reasoningLevels != null ||
            supportedParams.any { it in setOf("reasoning", "include_reasoning", "thinking") } ||
            obj.boolOf("supports_reasoning", "reasoning", "supports_thinking", "thinking") ||
            capabilities?.boolOf("reasoning", "thinking", "supports_reasoning") == true
        val supportsTemperature = "temperature" in supportedParams ||
            obj.boolOf("supports_temperature", "temperature")

        // OpenRouter pricing 为每 token 单价（字符串），换算 USD/1M；通用 *_per_m 字段已是每百万价。
        fun pricePerM(perToken: Double?, perM: Double?): Double? =
            perM ?: perToken?.let { it * 1_000_000.0 }
        val inputCost = pricePerM(
            pricing?.doubleOf("prompt", "input"),
            obj.doubleOf("input_cost_usd_per_m", "input_price_per_m")
        )
        val outputCost = pricePerM(
            pricing?.doubleOf("completion", "output"),
            obj.doubleOf("output_cost_usd_per_m", "output_price_per_m")
        )
        val cacheReadCost = pricePerM(
            pricing?.doubleOf("input_cache_read", "cache_read"),
            obj.doubleOf("cache_read_cost_usd_per_m")
        )
        val cacheWriteCost = pricePerM(
            pricing?.doubleOf("input_cache_write", "cache_write"),
            obj.doubleOf("cache_write_cost_usd_per_m")
        )

        val displayName = (obj["display_name"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["displayName"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { type != ProviderType.GEMINI }
            ?: id
        val isEmbedding = id.contains("embedding", ignoreCase = true) ||
            modality.contains("embedding", ignoreCase = true)

        val hasAny = contextTokens != null || inputTokens != null || outputTokens != null ||
            supportsVision || supportsImageOutput || supportsTools || supportsReasoning ||
            inputCost != null || outputCost != null || displayName != id
        if (!hasAny) continue
        result[id] = ModelMetadata(
            id = id,
            providerId = type.name.lowercase(),
            displayName = displayName,
            contextTokens = contextTokens ?: 0,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            supportsTools = supportsTools,
            supportsVision = supportsVision,
            supportsReasoning = supportsReasoning,
            supportsCustomTemperature = supportsTemperature,
            modelType = if (isEmbedding) ModelMetadata.ModelType.EMBEDDING else ModelMetadata.ModelType.CHAT,
            supportsImageOutput = supportsImageOutput,
            source = ModelMetadata.Source.INFERRED,
            reasoningLevels = reasoningLevels,
            reasoningCanDisable = reasoningObj?.boolOf("can_disable", "toggle", "optional") == true ||
                (reasoningLevels?.contains("none") == true),
            reasoningBudgetMin = reasoningObj?.intOf("budget_min", "min_budget_tokens"),
            reasoningBudgetMax = reasoningObj?.intOf("budget_max", "max_budget_tokens"),
            reasoningDefaultLevel = (reasoningObj?.get("default_effort") as? JsonPrimitive)
                ?.contentOrNull?.lowercase()
                ?: (reasoningObj?.get("default_level") as? JsonPrimitive)?.contentOrNull?.lowercase(),
            inputCostUsdPerM = inputCost,
            outputCostUsdPerM = outputCost,
            cacheReadCostUsdPerM = cacheReadCost,
            cacheWriteCostUsdPerM = cacheWriteCost
        )
    }
    return result
}
