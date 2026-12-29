package com.hulicode.feature.agent.data.provider

import android.util.Base64
import com.hulicode.core.util.AILogger
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.UrlSafety
import com.hulicode.feature.agent.data.remote.gemini.GeminiApi
import com.hulicode.feature.agent.data.remote.openai.ImageGenerationRequest as OpenAiImageRequest
import com.hulicode.feature.agent.data.remote.openai.ImageGenerationResponse
import com.hulicode.feature.agent.data.remote.openai.OpenAIApi
import com.hulicode.feature.agent.domain.provider.GeneratedImage
import com.hulicode.feature.agent.domain.provider.ImageGenerationPort
import com.hulicode.feature.agent.domain.provider.ImageGenerationRequest
import com.hulicode.feature.agent.domain.provider.ImageGenerationResult
import com.hulicode.feature.agent.domain.provider.ImageGenerationUsage
import com.hulicode.feature.agent.domain.provider.ProviderKeyRotator
import com.hulicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.hulicode.feature.agent.domain.provider.enrichWithHttpErrorBody
import com.hulicode.feature.agent.domain.provider.isKeySwitchFailure
import com.hulicode.feature.agent.domain.provider.joinUrl
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderKey
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import com.hulicode.feature.agent.domain.provider.model.bearerAuthorization
import com.hulicode.feature.agent.domain.provider.model.concurrencyGateId
import com.hulicode.feature.agent.domain.provider.model.effectiveMaxConcurrentRequests
import com.hulicode.feature.agent.domain.provider.model.sanitized
import com.hulicode.feature.agent.domain.provider.resolveCustomHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 生图端口的 data 实现：按 provider 类型分派到 OpenAI Images API 或 Gemini，内部处理
 * Key 轮换与失败上报、请求并发限流、HTTP 错误富化与响应解析，只把图片 base64 交给调用方落盘。
 */
@Singleton
class ImageGenerationClient @Inject constructor(
    private val openAIApi: OpenAIApi,
    private val geminiApi: GeminiApi,
    private val httpClient: OkHttpClient,
    private val keyRotator: ProviderKeyRotator,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter,
    private val freeModelQuota: FreeModelDailyQuota
) : ImageGenerationPort {

    override suspend fun generate(request: ImageGenerationRequest): ImageGenerationResult {
        // 总预算：单次生图（含 Gemini 多张串行调用与 URL 下载）必须有界，
        // 全局 OkHttp readTimeout=0 不兜底，挂死上游不能无限占住工具轮次。
        val bounded = request.copy(n = request.n.coerceIn(1, MAX_IMAGES_PER_REQUEST))
        return try {
            withTimeout(TOTAL_TIMEOUT_MS) { generateBounded(bounded) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ImageGenerationResult(
                images = emptyList(),
                failedCount = bounded.n,
                failureReason = "生图超时（${TOTAL_TIMEOUT_MS / 60_000} 分钟），已中断"
            )
        }
    }

    private suspend fun generateBounded(request: ImageGenerationRequest): ImageGenerationResult {
        // 装配前清洗：免费条目并发收敛/剥离鉴权头/清协议开关，直传未清洗配置也绕不过。
        val provider = request.provider.sanitized()
        val key = if (provider.effectiveApiKeys.isEmpty()) {
            if (!provider.hasUsableApiKey) throw IllegalStateException("「${provider.name}」未填写 API Key")
            ProviderKey(value = "")
        } else {
            keyRotator.activeKey(provider, request.sessionId)
                ?: throw IllegalStateException("「${provider.name}」的 Key 均在冷却中，请稍后重试")
        }
        // Gemini 官方图像模型走 Interactions 协议（v1beta/interactions），OpenAI 的
        // /v1/images/generations 端点打不通；设了 Gemini 生图模型时切独立通道，
        // OpenAI 特有的参数（size/quality/background 等）在 Gemini 分支里忽略。
        return if (provider.type == ProviderType.GEMINI) {
            generateViaGemini(provider, key, request)
        } else {
            generateViaOpenAi(provider, key, request)
        }
    }

    /** OpenAI Images 通道：单次请求返回全部图片（b64_json 或 url）。 */
    private suspend fun generateViaOpenAi(
        provider: AIProviderConfig,
        key: ProviderKey,
        request: ImageGenerationRequest
    ): ImageGenerationResult {
        val model = provider.effectiveModel
        val isGptImage = model.startsWith("gpt-image", ignoreCase = true)
        val isDalle3 = model.equals("dall-e-3", ignoreCase = true)
        FileLogger.i(TAG, "generateImage provider=${provider.id} model=$model prompt=${request.prompt} n=${request.n} size=${request.size}")

        // 地址跟随本次取用的 Key 条目：同一条 Key 配不同中转时也各走各的。
        val baseUrl = provider.effectiveBaseUrl(key)
        val url = if (provider.useFullUrl) baseUrl else joinUrl(baseUrl, "v1/images/generations")
        // 兼容性规则：
        // 1. 只有真正的官方 GPT Image 系列模型（如 gpt-image-1 / gpt-image-1.5）才支持 output_format，且其默认就返回 base64、不支持 response_format；
        // 2. 其它模型（DALL-E、各类聚合网关如 agnes/OneAPI/NewAPI/Flux/SD 等）必须传 response_format=b64_json 才会返回 base64，
        //    且绝对不能传 output_format（带上会直接被网关报 HTTP 400：output_format is not supported）。
        val body = OpenAiImageRequest(
            model = model,
            prompt = request.prompt,
            n = request.n,
            size = request.size,
            quality = request.quality,
            response_format = if (!isGptImage) "b64_json" else null,
            output_format = if (isGptImage) request.outputFormat else null,
            background = if (isGptImage) request.background else null,
            moderation = if (isGptImage) request.moderation else null,
            style = if (isDalle3) request.style else null
        )
        var seq = 0
        try {
            seq = AILogger.logRequest(request.sessionId, provider.id, model, "POST", url, body)
            val response = requestConcurrencyLimiter.withPermit(
                provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()
            ) {
                // 生图是真实生成请求：实际发送时计数（排队取消不计）。
                freeModelQuota.recordSend(baseUrl, model, key.value, provider.customHeaders)
                openAIApi.createImage(
                    url = url,
                    authorization = bearerAuthorization(key.value),
                    extraHeaders = resolveCustomHeaders(provider.customHeaders, request.sessionId, key.value),
                    request = body
                )
            }
            AILogger.logResponse(request.sessionId, provider.id, response, seq)
            return collectOpenAiImages(response)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failure(e, provider.id, key.id, request.sessionId, seq, "generateImage", "生图调用失败")
        }
    }

    /** 把每条结果解析为 base64：优先 b64_json，否则下载 url；单条失败计入 failedCount。 */
    private suspend fun collectOpenAiImages(response: ImageGenerationResponse): ImageGenerationResult {
        val images = mutableListOf<GeneratedImage>()
        var failedCount = 0
        var totalBase64Chars = 0L
        // 上游返回条数不可信：只取请求上限内的，多余的直接计失败不下载。
        response.data.take(MAX_IMAGES_PER_REQUEST).forEachIndexed { index, item ->
            try {
                val base64 = when {
                    !item.b64_json.isNullOrBlank() -> item.b64_json
                    !item.url.isNullOrBlank() -> Base64.encodeToString(
                        withContext(Dispatchers.IO) { downloadImageBytes(item.url) },
                        Base64.NO_WRAP
                    )
                    else -> throw IOException("结果中缺少 base64 与 URL")
                }
                // 单张与总量双封顶：b64_json 此前不经任何大小校验直接进内存/落盘。
                if (base64.length > MAX_IMAGE_BASE64_CHARS) {
                    throw IOException("生成图片超过 ${MAX_IMAGE_BYTES / 1024 / 1024}MB 限制")
                }
                totalBase64Chars += base64.length
                if (totalBase64Chars > MAX_TOTAL_BASE64_CHARS) {
                    throw IOException("生成图片总量超过上限")
                }
                images += GeneratedImage(base64)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedCount++
                FileLogger.w(TAG, "处理第 ${index + 1} 张生图结果失败", e)
            }
        }
        if (response.data.size > MAX_IMAGES_PER_REQUEST) {
            failedCount += response.data.size - MAX_IMAGES_PER_REQUEST
        }
        return ImageGenerationResult(
            images = images,
            failedCount = failedCount,
            usage = response.usage?.let {
                ImageGenerationUsage(it.input_tokens, it.output_tokens, it.total_tokens)
            }
        )
    }

    /**
     * Gemini 生图通道：跟随 provider 的 useResponseApi 设置。开启走 Interactions 非流式端点
     * （从 `steps` 时间线解析图片）；关闭（默认）走 generateContent（图像模型原生支持，从
     * candidates[].parts 的 inlineData 解析）。多张走多次调用；OpenAI 特有参数忽略。
     */
    private suspend fun generateViaGemini(
        provider: AIProviderConfig,
        key: ProviderKey,
        request: ImageGenerationRequest
    ): ImageGenerationResult {
        FileLogger.i(TAG, "generateImage(Gemini) provider=${provider.id} model=${provider.effectiveModel} prompt=${request.prompt} n=${request.n}")
        return if (provider.useResponseApi) {
            generateViaGeminiInteractions(provider, key, request)
        } else {
            generateViaGeminiGenerateContent(provider, key, request)
        }
    }

    /** Interactions 通道：非流式 createInteraction，从响应 steps 提取图片。 */
    private suspend fun generateViaGeminiInteractions(
        provider: AIProviderConfig,
        key: ProviderKey,
        request: ImageGenerationRequest
    ): ImageGenerationResult {
        val model = provider.effectiveModel
        val sessionId = request.sessionId
        val baseUrl = provider.effectiveBaseUrl(key)
        val url = if (provider.useFullUrl) baseUrl else joinUrl(baseUrl, "v1beta/interactions")
        val images = mutableListOf<GeneratedImage>()
        var failedCount = 0
        var lastSeq = 0
        var totalBase64Chars = 0L
        var usage: ImageGenerationUsage? = null
        try {
            for (index in 0 until request.n) {
                // 已凑够请求张数就停：多调一次就是多计一次费。
                if (images.size >= request.n) break
                val body = mapOf("model" to model, "input" to request.prompt, "store" to false)
                lastSeq = AILogger.logRequest(sessionId, provider.id, model, "POST", url, body)
                val response = requestConcurrencyLimiter.withPermit(
                    provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()
                ) {
                    freeModelQuota.recordSend(baseUrl, model, key.value, provider.customHeaders)
                    geminiApi.createInteraction(
                        url = url,
                        apiKey = key.value,
                        extraHeaders = resolveCustomHeaders(provider.customHeaders, sessionId, key.value),
                        request = body
                    )
                }
                AILogger.logResponse(sessionId, provider.id, response, lastSeq)
                // 多次调用的用量逐次累计（含失败那次），总量计费不漏。
                usage = mergeUsage(usage, interactionsUsage(response))
                val status = response.get("status")?.takeIf { it.isJsonPrimitive }?.asString
                if (status == "failed" || status == "cancelled" || status == "budget_exceeded") {
                    val reason = response.get("errors")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
                        ?: "Gemini 生图失败（status=$status）"
                    failedCount += request.n - index
                    return ImageGenerationResult(images, failedCount, reason, usage)
                }
                val parsed = parseInteractionSteps(response.get("steps")?.takeIf { it.isJsonArray }?.asJsonArray)
                    .images.filter { it.base64Data.length <= MAX_IMAGE_BASE64_CHARS }.map { GeneratedImage(it.base64Data) }
                val accepted = acceptWithinTotal(parsed, images.size, request.n, totalBase64Chars)
                images += accepted.first
                totalBase64Chars += accepted.first.sumOf { it.base64Data.length.toLong() }
                failedCount += accepted.second
                if (parsed.isEmpty()) failedCount++
                if (index == 0 && parsed.isEmpty() && request.n > 1) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failure(
                e, provider.id, key.id, sessionId, lastSeq, "generateImage(Gemini)", "Gemini 生图调用失败",
                images = images, failedCount = maxOf(failedCount, request.n - images.size),
                usage = usage
            )
        }
        return ImageGenerationResult(images, failedCount, usage = usage)
    }

    /**
     * generateContent 通道：图像模型（Nano Banana）原生支持该端点，图片在
     * candidates[].content.parts 的 inlineData（camelCase）中整块返回。
     */
    private suspend fun generateViaGeminiGenerateContent(
        provider: AIProviderConfig,
        key: ProviderKey,
        request: ImageGenerationRequest
    ): ImageGenerationResult {
        val model = provider.effectiveModel
        val sessionId = request.sessionId
        val baseUrl = provider.effectiveBaseUrl(key)
        val url = if (provider.useFullUrl) baseUrl else joinUrl(baseUrl, "v1beta/models/$model:generateContent")
        val images = mutableListOf<GeneratedImage>()
        var failedCount = 0
        var lastSeq = 0
        var totalBase64Chars = 0L
        var usage: ImageGenerationUsage? = null
        try {
            for (index in 0 until request.n) {
                if (images.size >= request.n) break
                val body = mapOf(
                    "contents" to listOf(mapOf("parts" to listOf(mapOf("text" to request.prompt))))
                )
                lastSeq = AILogger.logRequest(sessionId, provider.id, model, "POST", url, body)
                val response = requestConcurrencyLimiter.withPermit(
                    provider.concurrencyGateId(), provider.effectiveMaxConcurrentRequests()
                ) {
                    freeModelQuota.recordSend(baseUrl, model, key.value, provider.customHeaders)
                    geminiApi.generateContent(
                        url = url,
                        apiKey = key.value,
                        extraHeaders = resolveCustomHeaders(provider.customHeaders, sessionId, key.value),
                        request = body
                    )
                }
                AILogger.logResponse(sessionId, provider.id, response, lastSeq)
                usage = mergeUsage(usage, generateContentUsage(response))
                val parsed = extractGenerateContentImageData(response).filter { it.length <= MAX_IMAGE_BASE64_CHARS }.map { GeneratedImage(it) }
                val accepted = acceptWithinTotal(parsed, images.size, request.n, totalBase64Chars)
                images += accepted.first
                totalBase64Chars += accepted.first.sumOf { it.base64Data.length.toLong() }
                failedCount += accepted.second
                if (parsed.isEmpty()) failedCount++
                if (index == 0 && parsed.isEmpty() && request.n > 1) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failure(
                e, provider.id, key.id, sessionId, lastSeq, "generateImage(Gemini)", "Gemini 生图调用失败",
                images = images, failedCount = maxOf(failedCount, request.n - images.size),
                usage = usage
            )
        }
        return ImageGenerationResult(images, failedCount, usage = usage)
    }

    /**
     * 在张数与总量双上限内接受图片：超出请求张数的不收（已计费但不落盘），
     * 超出总量上限的计失败。与 OpenAI 通道的总量封顶对齐，Gemini 多张串行
     * 此前只有单张上限，10 张 × 20MB 可把总量撑到 200MB。
     * 返回 (接受的图片, 因总量超限拒绝的张数)。
     */
    private fun acceptWithinTotal(
        parsed: List<GeneratedImage>,
        currentCount: Int,
        requestedN: Int,
        currentTotalChars: Long
    ): Pair<List<GeneratedImage>, Int> {
        val accepted = mutableListOf<GeneratedImage>()
        var rejected = 0
        var total = currentTotalChars
        for (image in parsed) {
            if (currentCount + accepted.size >= minOf(requestedN, MAX_IMAGES_PER_REQUEST)) break
            if (total + image.base64Data.length > MAX_TOTAL_BASE64_CHARS) {
                rejected++
                continue
            }
            total += image.base64Data.length
            accepted += image
        }
        return accepted to rejected
    }

    /** 累计多次生图调用的用量；任一为空时取另一方。数值钳到非负，防异常上游负数污染统计。 */
    private fun mergeUsage(
        current: ImageGenerationUsage?,
        next: ImageGenerationUsage?
    ): ImageGenerationUsage? {
        if (next == null) return current
        val safe = ImageGenerationUsage(
            next.inputTokens.coerceAtLeast(0),
            next.outputTokens.coerceAtLeast(0),
            next.totalTokens.coerceAtLeast(0)
        )
        if (current == null) return safe
        return ImageGenerationUsage(
            current.inputTokens + safe.inputTokens,
            current.outputTokens + safe.outputTokens,
            current.totalTokens + safe.totalTokens
        )
    }

    private fun interactionsUsage(response: com.google.gson.JsonObject): ImageGenerationUsage? {
        val usage = parseInteractionsUsage(
            response.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
        )
        if (usage.inputTokens == 0 && usage.outputTokens == 0) return null
        return ImageGenerationUsage(
            usage.inputTokens, usage.outputTokens, usage.inputTokens + usage.outputTokens
        )
    }

    private fun generateContentUsage(response: com.google.gson.JsonObject): ImageGenerationUsage? {
        val metadata = response.get("usageMetadata")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return null
        fun intField(name: String): Int =
            metadata.get(name)?.takeIf { it.isJsonPrimitive }?.asInt?.coerceAtLeast(0) ?: 0
        val input = intField("promptTokenCount")
        // candidatesTokenCount 不含思考 token，思考按输出价计费，两者相加。
        val output = intField("candidatesTokenCount") + intField("thoughtsTokenCount")
        if (input == 0 && output == 0) return null
        val total = intField("totalTokenCount").takeIf { it > 0 } ?: (input + output)
        return ImageGenerationUsage(input, output, total)
    }

    /** 从 generateContent 响应提取图片 base64 列表（inlineData / inline_data 都认）。 */
    private fun extractGenerateContentImageData(response: com.google.gson.JsonObject): List<String> {
        val parts = response.get("candidates")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("content")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("parts")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return emptyList()
        return parts.mapNotNull { partEl ->
            val part = partEl.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val inline = part.get("inlineData") ?: part.get("inline_data")
            (inline?.takeIf { it.isJsonObject }?.asJsonObject)?.get("data")
                ?.takeIf { it.isJsonPrimitive }?.asString
                ?.takeIf { it.isNotBlank() }
        }
    }

    /** 调用失败收尾：富化 HTTP 错误体、命中切换条件时上报 Key 失败、记日志，并带回已取回的部分结果。 */
    private fun failure(
        e: Exception,
        providerId: String,
        keyId: String,
        sessionId: String?,
        seq: Int,
        call: String,
        fallbackMessage: String,
        images: List<GeneratedImage> = emptyList(),
        failedCount: Int = 0,
        usage: ImageGenerationUsage? = null
    ): ImageGenerationResult {
        val enriched = e.enrichWithHttpErrorBody()
        if (enriched.isKeySwitchFailure()) keyRotator.reportFailure(providerId, sessionId, keyId)
        FileLogger.e(TAG, "$call 失败", enriched)
        AILogger.logError(sessionId, providerId, enriched, seq)
        return ImageGenerationResult(images, failedCount, enriched.message ?: fallbackMessage, usage)
    }

    private fun downloadImageBytes(url: String): ByteArray {
        // 不自动跟随重定向：逐跳校验目标地址，阻止响应里的图片 URL / 3xx 指向内网服务。
        val client = httpClient.newBuilder()
            .followRedirects(false)
            .callTimeout(DOWNLOAD_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(DOWNLOAD_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        var current = url
        for (hop in 0..3) {
            // DNS 钉住校验时地址集，防 rebinding TOCTOU（逐跳重新校验+钉住）。
            val pinned = UrlSafety.pinnedClient(client, current)
            val req = Request.Builder().url(current).build()
            pinned.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    val location = resp.header("Location")
                        ?: throw IOException("下载图片重定向缺少 Location: $current")
                    current = try {
                        java.net.URI(current).resolve(location).toString()
                    } catch (e: Exception) {
                        throw IOException("下载图片重定向地址非法: $location")
                    }
                } else {
                    if (!resp.isSuccessful) throw IOException("下载图片失败 HTTP ${resp.code}: $current")
                    val body = resp.body ?: throw IOException("图片响应体为空：$current")
                    val contentLength = body.contentLength()
                    if (contentLength > MAX_IMAGE_BYTES) {
                        throw IOException("图片超过 ${MAX_IMAGE_BYTES / 1024 / 1024}MB 限制")
                    }
                    val initialSize = contentLength.takeIf { it in 1..MAX_IMAGE_BYTES }?.toInt() ?: DEFAULT_BUFFER_SIZE
                    val output = ByteArrayOutputStream(initialSize)
                    body.byteStream().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_IMAGE_BYTES) {
                                throw IOException("图片超过 ${MAX_IMAGE_BYTES / 1024 / 1024}MB 限制")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                    return output.toByteArray()
                }
            }
        }
        throw IOException("下载图片重定向次数过多: $url")
    }

    private companion object {
        // 日志标签沿用拆分前的名字，既有日志过滤仍能命中。
        const val TAG = "GenerateImageTool"
        const val MAX_IMAGE_BYTES = ImageGenerationPort.MAX_IMAGE_BYTES
        /** 单次请求图片张数上限（工具层通常 ≤4，这里做硬封顶）。 */
        const val MAX_IMAGES_PER_REQUEST = 10
        /** 生图总时限（含多张串行与下载）。 */
        const val TOTAL_TIMEOUT_MS = 10L * 60_000L
        const val DOWNLOAD_TIMEOUT_MS = 60_000L
        /** 单张 base64 字符上限（≈ MAX_IMAGE_BYTES 字节）。 */
        val MAX_IMAGE_BASE64_CHARS = (MAX_IMAGE_BYTES / 3 * 4 + 4).toInt()
        const val MAX_TOTAL_BASE64_CHARS = 64L * 1024 * 1024
    }
}
