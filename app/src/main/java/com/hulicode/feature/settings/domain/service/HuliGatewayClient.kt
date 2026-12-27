package com.hulicode.feature.settings.domain.service

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.net.AppProxy
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Huli 公益站网关地址占位：网关 Worker 部署后填入正式域名（形如 https://gateway.example.com，
 * 不要带路径与结尾斜杠）。为空时公益站账号登录入口显示「尚未开通」，不发起任何请求。
 */
const val DEFAULT_HULI_GATEWAY_URL = "https://huli-gateway.huli-1ec.workers.dev"

/** 公益站账号登录落库的供应商固定 id：重复登录更新同一条配置，不产生重复供应商。 */
const val HULI_GATEWAY_PROVIDER_ID = "huli-gateway"

/** 旧公益站预设地址：手动按预设添加的供应商也按公益站账号配置对待（备份不带令牌）。 */
const val HULI_LEGACY_PUBLIC_BASE_URL = "https://aiapi.huliaiya.icu"

/**
 * 是否公益站账号供应商（固定 id，或 Base URL 指向网关 / 旧预设地址）。
 * 这类配置的 apiKey 是账号令牌：备份导出一律剥离、导入一律清空，需重新登录。
 */
fun isHuliGatewayProviderIdentity(id: String, baseUrl: String): Boolean {
    if (id == HULI_GATEWAY_PROVIDER_ID) return true
    val normalized = HuliGatewayClient.normalizeGatewayUrl(baseUrl)
    return normalized.isNotEmpty() && normalized in setOf(
        HuliGatewayClient.normalizeGatewayUrl(DEFAULT_HULI_GATEWAY_URL),
        HuliGatewayClient.normalizeGatewayUrl(HULI_LEGACY_PUBLIC_BASE_URL)
    )
}

/** 网关账号信息（account 字段）。email / avatarUrl 可能为空。 */
data class HuliGatewayAccount(
    val id: String,
    val displayName: String,
    val email: String,
    val avatarUrl: String,
    val provider: String
)

/** 今日额度（quota 字段）。resetAt 为服务端给出的重置时间文本，原样展示。 */
data class HuliGatewayQuota(
    val dailyLimit: Int,
    val usedToday: Int,
    val remaining: Int,
    val resetAt: String
)

/** 登录成功返回的账号令牌会话：token 即写入供应商 apiKey 的凭据。 */
data class HuliGatewaySession(
    val token: String,
    val expiresAt: String,
    val account: HuliGatewayAccount
)

/** 已登录态查询结果：账号 + 今日额度（quota 可能缺失）。 */
data class HuliGatewayMe(
    val account: HuliGatewayAccount,
    val quota: HuliGatewayQuota?
)

/** GitHub 设备码申请结果：userCode 展示给用户，verificationUri 在浏览器打开输入。 */
data class HuliGitHubDeviceCode(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val expiresInSeconds: Int,
    val intervalSeconds: Int
)

/** GitHub 设备码轮询结果。 */
sealed interface HuliGitHubPollResult {
    data class Success(val accessToken: String) : HuliGitHubPollResult
    data object Pending : HuliGitHubPollResult
    data object SlowDown : HuliGitHubPollResult
    data object Expired : HuliGitHubPollResult
    data object Denied : HuliGitHubPollResult
    data class Error(val message: String) : HuliGitHubPollResult
}

/** 网关请求失败：message 优先取服务端 error.message，code / type 为服务端错误码（可能为空）。 */
class HuliGatewayException(
    message: String,
    val code: String = "",
    val type: String = "",
    val httpStatus: Int = 0
) : Exception(message)

/**
 * Huli 公益站网关客户端：GitHub 设备码 / 邮箱验证码登录换账号令牌，再拉模型组装供应商。
 *
 * 网关契约（错误统一为 error 对象，含 message / type / code）：
 * - POST auth/github、auth/email/verify 返回 token + account
 * - POST auth/email/request 发送邮箱验证码（邮件未配置时 501）
 * - GET auth/me、POST auth/logout、GET v1/models 均带 Bearer 账号令牌
 *
 * 放在 domain/service：presentation 只依赖本类，不触碰 data 层实现细节。
 * 与其它网络组件一致，OkHttpClient 挂 [AppProxy.okHttpAuthenticator] 随全局代理走。
 * JSON 解析与地址规范化等纯逻辑抽在 companion 中，便于单测。
 */
class HuliGatewayClient(
    gatewayUrl: String = DEFAULT_HULI_GATEWAY_URL
) {
    /** 规范化后的网关根地址（无结尾斜杠、无 v1 后缀）；未配置时为空串。 */
    val gatewayUrl: String = normalizeGatewayUrl(gatewayUrl)

    /** 网关地址是否已配置且为合法 http(s) 地址；未配置时 UI 显示「尚未开通」。 */
    val isConfigured: Boolean get() = isValidGatewayUrl(gatewayUrl)

    /** 用 GitHub access token 换公益站账号令牌。 */
    suspend fun githubLogin(githubToken: String): HuliGatewaySession {
        val body = JsonObject().apply { addProperty("github_token", githubToken) }
        return parseSession(postJson("auth/github", body))
    }

    /** 发送邮箱验证码；网关未配置邮件服务时抛带服务端 message 的 [HuliGatewayException]。 */
    suspend fun requestEmailCode(email: String) {
        val body = JsonObject().apply { addProperty("email", email.trim()) }
        postJson("auth/email/request", body)
    }

    /** 用邮箱 + 验证码换公益站账号令牌。 */
    suspend fun verifyEmail(email: String, code: String): HuliGatewaySession {
        val body = JsonObject().apply {
            addProperty("email", email.trim())
            addProperty("code", code.trim())
        }
        return parseSession(postJson("auth/email/verify", body))
    }

    /** 查询已登录账号与今日额度；令牌失效时抛异常，UI 据此回落到未登录态。 */
    suspend fun me(token: String): HuliGatewayMe = parseMe(getJson("auth/me", token))

    /** 注销账号令牌（服务端失效）；本地清 apiKey 由调用方在成功或失败后都执行。 */
    suspend fun logout(token: String) {
        postJson("auth/logout", JsonObject(), token)
    }

    /** 拉取网关可用模型 id 列表（OpenAI 风格 data 数组）。 */
    suspend fun fetchModelIds(token: String): List<String> =
        parseModelIds(getJson("v1/models", token))

    /**
     * 申请 GitHub 设备码（复用 hulicode-app 的 client_id，设备码流不需要 client_secret）。
     * verification_uri 必须校验为 github.com 的 https 地址，否则拒绝打开。
     */
    suspend fun requestGitHubDeviceCode(): HuliGitHubDeviceCode = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", GITHUB_APP_CLIENT_ID)
            .build()
        val req = Request.Builder()
            .url(GITHUB_DEVICE_CODE_URL)
            .header("Accept", "application/json")
            .post(form)
            .build()
        executeText(req).let { parseGitHubDeviceCode(it) }
    }

    /** 轮询 GitHub 设备码授权状态；成功时返回 GitHub access token。 */
    suspend fun pollGitHubDeviceToken(deviceCode: String): HuliGitHubPollResult =
        withContext(Dispatchers.IO) {
            val form = FormBody.Builder()
                .add("client_id", GITHUB_APP_CLIENT_ID)
                .add("device_code", deviceCode)
                .add("grant_type", GITHUB_DEVICE_GRANT_TYPE)
                .build()
            val req = Request.Builder()
                .url(GITHUB_ACCESS_TOKEN_URL)
                .header("Accept", "application/json")
                .post(form)
                .build()
            parseGitHubPollResult(executeText(req))
        }

    private suspend fun postJson(path: String, body: JsonObject, token: String? = null): String =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$gatewayUrl/$path")
                .header("Accept", "application/json")
                .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeGateway(req)
        }

    private suspend fun getJson(path: String, token: String): String =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("$gatewayUrl/$path")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
            executeGateway(req)
        }

    /** 执行网关请求：非 2xx 或响应带 error 对象时抛带服务端 message 的异常。 */
    private fun executeGateway(req: Request): String {
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseGatewayError(text, resp.code)
            parseGatewayErrorOrNull(text, resp.code)?.let { throw it }
            return text
        }
    }

    /** 执行 GitHub 设备码请求：错误以响应体 error 字段表达，交给纯解析逻辑处理。 */
    private fun executeText(req: Request): String {
        SHARED_CLIENT.newCall(req).execute().use { resp ->
            return resp.body?.string().orEmpty()
        }
    }

    companion object {
        /**
         * GitHub App hulicode-app 的 client_id（与凭据快速登录同一 App，设备码流无需 secret）。
         * 该 App 必须在设置里启用 Device Flow。
         */
        const val GITHUB_APP_CLIENT_ID = "Iv23lirqBv55N7kHJNZR"

        private const val GITHUB_DEVICE_CODE_URL = "https://github.com/login/device/code"
        private const val GITHUB_ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
        private const val GITHUB_DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val SHARED_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        }

        /**
         * 规范化网关地址：去首尾空白与结尾斜杠，并剥掉结尾的 v1 段
         * （部署时若误填带 v1 的地址，接口拼接不会翻倍）。空输入返回空串。
         */
        fun normalizeGatewayUrl(raw: String): String {
            var url = raw.trim().trimEnd('/')
            if (url.endsWith("/v1", ignoreCase = true)) {
                url = url.dropLast(3).trimEnd('/')
            }
            return url
        }

        /** 网关地址是否可用：http(s) 协议、带主机名、无用户信息。 */
        fun isValidGatewayUrl(url: String): Boolean {
            val normalized = normalizeGatewayUrl(url)
            if (normalized.isEmpty()) return false
            val parsed = runCatching { URI(normalized) }.getOrNull() ?: return false
            val scheme = parsed.scheme?.lowercase()
            return (scheme == "https" || scheme == "http") &&
                !parsed.host.isNullOrBlank() &&
                parsed.userInfo == null
        }

        /** 解析登录成功响应（token + expires_at + account）。 */
        fun parseSession(body: String): HuliGatewaySession {
            val obj = parseObject(body)
            val token = obj.stringOrEmpty("token")
            if (token.isBlank()) throw HuliGatewayException("gateway_login_no_token")
            return HuliGatewaySession(
                token = token,
                expiresAt = obj.stringOrEmpty("expires_at"),
                account = parseAccount(obj.getAsJsonObject("account"))
            )
        }

        /** 解析 auth/me 响应（account + quota，quota 可缺失）。 */
        fun parseMe(body: String): HuliGatewayMe {
            val obj = parseObject(body)
            val quotaObj = obj.getAsJsonObject("quota")
            return HuliGatewayMe(
                account = parseAccount(obj.getAsJsonObject("account")),
                quota = quotaObj?.let {
                    HuliGatewayQuota(
                        dailyLimit = it.intOrZero("daily_limit"),
                        usedToday = it.intOrZero("used_today"),
                        remaining = it.intOrZero("remaining"),
                        resetAt = it.stringOrEmpty("reset_at")
                    )
                }
            )
        }

        /** 解析 OpenAI 风格模型列表，取 data 数组中每项 id，去空白去重保序。 */
        fun parseModelIds(body: String): List<String> {
            val obj = parseObject(body)
            val data = obj.getAsJsonArray("data") ?: return emptyList()
            return data.mapNotNull { element ->
                runCatching { element.asJsonObject.stringOrEmpty("id") }.getOrNull()
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }

        /** 解析网关错误响应为异常；无 error.message 时回退到 HTTP 状态文本。 */
        fun parseGatewayError(body: String, httpStatus: Int): HuliGatewayException =
            parseGatewayErrorOrNull(body, httpStatus)
                ?: HuliGatewayException("gateway_http_$httpStatus", httpStatus = httpStatus)

        /** 响应带 error 对象时返回对应异常，否则 null（2xx 响应也可能带 error）。 */
        fun parseGatewayErrorOrNull(body: String, httpStatus: Int): HuliGatewayException? {
            val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return null
            val error = obj.getAsJsonObject("error") ?: return null
            val message = error.stringOrEmpty("message")
            if (message.isBlank()) return null
            return HuliGatewayException(
                message = message,
                code = error.stringOrEmpty("code"),
                type = error.stringOrEmpty("type"),
                httpStatus = httpStatus
            )
        }

        /** 解析 GitHub 设备码申请响应；带 error 或 verification_uri 不可信时抛异常。 */
        fun parseGitHubDeviceCode(body: String): HuliGitHubDeviceCode {
            val obj = parseObject(body)
            obj.stringOrEmpty("error").takeIf { it.isNotBlank() }?.let {
                throw HuliGatewayException(it)
            }
            val verificationUri = obj.stringOrEmpty("verification_uri")
            if (!isTrustedGitHubVerificationUri(verificationUri)) {
                throw HuliGatewayException("untrusted_verification_uri")
            }
            val deviceCode = obj.stringOrEmpty("device_code")
            val userCode = obj.stringOrEmpty("user_code")
            if (deviceCode.isBlank() || userCode.isBlank()) {
                throw HuliGatewayException("github_device_code_incomplete")
            }
            return HuliGitHubDeviceCode(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = verificationUri,
                expiresInSeconds = obj.intOrZero("expires_in").takeIf { it > 0 } ?: 900,
                intervalSeconds = obj.intOrZero("interval").takeIf { it > 0 } ?: 5
            )
        }

        /** 解析 GitHub 设备码轮询响应。 */
        fun parseGitHubPollResult(body: String): HuliGitHubPollResult {
            val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return HuliGitHubPollResult.Error("invalid_response")
            obj.stringOrEmpty("access_token").takeIf { it.isNotBlank() }?.let {
                return HuliGitHubPollResult.Success(it)
            }
            return when (val error = obj.stringOrEmpty("error")) {
                "authorization_pending" -> HuliGitHubPollResult.Pending
                "slow_down" -> HuliGitHubPollResult.SlowDown
                "expired_token", "token_expired" -> HuliGitHubPollResult.Expired
                "access_denied" -> HuliGitHubPollResult.Denied
                else -> HuliGitHubPollResult.Error(error.ifBlank { "unknown_error" })
            }
        }

        /** verification_uri 只信任 github.com 的 https 地址（无用户信息、标准端口）。 */
        fun isTrustedGitHubVerificationUri(uri: String): Boolean {
            val parsed = runCatching { URI(uri.trim()) }.getOrNull() ?: return false
            return parsed.scheme.equals("https", ignoreCase = true) &&
                parsed.host.equals("github.com", ignoreCase = true) &&
                parsed.userInfo == null &&
                (parsed.port == -1 || parsed.port == 443)
        }

        private fun parseObject(body: String): JsonObject =
            runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: throw HuliGatewayException("gateway_invalid_response")

        private fun parseAccount(obj: JsonObject?): HuliGatewayAccount {
            if (obj == null) return HuliGatewayAccount("", "", "", "", "")
            return HuliGatewayAccount(
                id = obj.stringOrEmpty("id"),
                displayName = obj.stringOrEmpty("display_name"),
                email = obj.stringOrEmpty("email"),
                avatarUrl = obj.stringOrEmpty("avatar_url"),
                provider = obj.stringOrEmpty("provider")
            )
        }

        private fun JsonObject.stringOrEmpty(key: String): String {
            val element = get(key) ?: return ""
            if (element.isJsonNull) return ""
            return runCatching { element.asString }.getOrDefault("")
        }

        private fun JsonObject.intOrZero(key: String): Int {
            val element = get(key) ?: return 0
            if (element.isJsonNull) return 0
            return runCatching { element.asInt }.getOrDefault(0)
        }
    }
}

/**
 * 在已有供应商中找公益站那条：优先固定 id [HULI_GATEWAY_PROVIDER_ID]，
 * 其次 Base URL 与网关地址或旧公益站预设地址一致的（预设新建的供应商 id 是时间戳）。
 */
fun findHuliGatewayProvider(
    providers: List<AIProviderConfig>,
    gatewayUrl: String,
    legacyPublicBaseUrl: String
): AIProviderConfig? {
    providers.firstOrNull { it.id == HULI_GATEWAY_PROVIDER_ID }?.let { return it }
    val targets = listOf(gatewayUrl, legacyPublicBaseUrl)
        .map { HuliGatewayClient.normalizeGatewayUrl(it) }
        .filter { it.isNotEmpty() }
        .toSet()
    if (targets.isEmpty()) return null
    return providers.firstOrNull {
        HuliGatewayClient.normalizeGatewayUrl(it.baseUrl) in targets
    }
}

/**
 * 组装登录成功后落库的供应商配置：
 * - 已有公益站供应商时复用其 id 与其它设置（代理、请求头等），只更新令牌 / 地址 / 模型；
 * - 没有时新建固定 id 配置。名称用公益站名（已有配置保留用户改过的名称）。
 * - type 固定 OPENAI，apiKey 为账号令牌，default / selected 取第一个模型（无模型时保留原值）。
 */
fun buildHuliGatewayProvider(
    existing: AIProviderConfig?,
    publicName: String,
    gatewayUrl: String,
    token: String,
    modelIds: List<String>
): AIProviderConfig {
    val models = modelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val firstModel = models.firstOrNull()
    val base = existing ?: AIProviderConfig(
        id = HULI_GATEWAY_PROVIDER_ID,
        name = publicName,
        type = ProviderType.OPENAI,
        apiKey = token,
        baseUrl = HuliGatewayClient.normalizeGatewayUrl(gatewayUrl),
        defaultModel = firstModel.orEmpty(),
        models = models,
        selectedModel = firstModel.orEmpty()
    )
    return base.copy(
        name = if (existing == null || existing.name.isBlank()) publicName else existing.name,
        type = ProviderType.OPENAI,
        vendorProfileId = null,
        apiKey = token,
        multiKeyEnabled = false,
        baseUrl = HuliGatewayClient.normalizeGatewayUrl(gatewayUrl),
        models = models,
        defaultModel = firstModel ?: base.defaultModel,
        selectedModel = firstModel ?: base.selectedModel,
        isEnabled = true,
        useFullUrl = false
    )
}
