package com.hulicode.feature.agent.domain.provider.model

import com.hulicode.core.net.ProxyType

data class AIProviderConfig(
    val id: String,
    val name: String,
    val type: ProviderType,
    val apiKey: String,
    /** 多 Key 模式开关：开启后从 [apiKeys] 轮换取用，关闭时只用 [apiKey]。 */
    val multiKeyEnabled: Boolean = false,
    /** 多 Key 模式下的候选 Key（按列表顺序优先，各条自带调度权重）。 */
    val apiKeys: List<ProviderKey> = emptyList(),
    /** 多 Key 取用策略：顺序（失败才切）或轮询（新会话轮流起步）。 */
    val keyRotationStrategy: KeyRotationStrategy = KeyRotationStrategy.SEQUENTIAL,
    /** 已废弃：早期「连续失败达阈值才切」的阈值。现在命中 [keySwitchStatusCodes] 即立即切换，保留仅为兼容旧数据库列。 */
    val keyFailoverThreshold: Int = 2,
    /** 被切走的 Key 冷却多少分钟后重新纳入候选；0 表示不冷却。 */
    val keyCooldownMinutes: Int = 5,
    /** 命中即触发多 Key 自动切换的 HTTP 状态码；留空时回退 [DEFAULT_KEY_SWITCH_STATUS_CODES]。 */
    val keySwitchStatusCodes: List<Int> = emptyList(),
    /** 同一提供商同时在途的 AI 请求上限；0 表示不限，超出部分按 FIFO 等待。 */
    val maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS,
    val baseUrl: String,
    val defaultModel: String,
    /** 该提供商已添加的可用模型列表（拉取或手动添加）。 */
    val models: List<String> = emptyList(),
    /** 当前选中使用的模型；为空时回退到 defaultModel。 */
    val selectedModel: String = defaultModel,
    val isEnabled: Boolean = true,
    val useFullUrl: Boolean = false,
    val useResponseApi: Boolean = false,
    /** OpenAI Responses 长链工作流通过持久 WebSocket 续传。 */
    val useResponseWebSocket: Boolean = false,
    /** Anthropic 显式缓存断点（cache_control）。仅 ANTHROPIC 类型生效，默认开启。 */
    val anthropicCacheBreakpoints: Boolean = true,
    /** Chat Completion 路径发送 prompt_cache_key（shard 路由）。仅 OPENAI 类型生效，默认关闭。 */
    val openaiChatCacheKey: Boolean = false,
    /** 自定义面板脚本路径（位于 ~/.hulicode/scripts/，或绝对路径/自定义命令）。 */
    val dashboardScriptPath: String = "",
    /** 自定义面板自动刷新间隔（分钟），0 表示仅进入时/手动刷新，支持 1, 3, 5, 10 等。默认 5 分钟。 */
    val dashboardRefreshInterval: Int = 5,
    /**
     * 自定义请求头（Header 名 -> 值），完全覆盖该提供商所有请求的同名默认头。
     * 值支持占位符 `{{SESSION_ID}}`（会话 id）与 `{{API_KEY}}`（本次实际取用的 Key），
     * 发送请求前由 provider 适配器替换后写出。
     */
    val customHeaders: Map<String, String> = emptyMap(),
    /** 提供商列表排序序号，越小越靠前；-1 表示未分配（保存时取 max+1 排到末尾）。 */
    val sortOrder: Int = -1,
    /** 单独为该提供商配置代理（关闭时跟随全局代理设置）。 */
    val proxyEnabled: Boolean = false,
    val proxyType: ProxyType = ProxyType.HTTP,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    /**
     * 自定义面板 (DIY) 脚本参数（Key-Value）。
     * 执行面板脚本时注入为额外环境变量 `HULICODE_KEY_<KEY>`，
     * 值支持引用提供商配置占位符，如 `{{PROVIDER_API_KEY}}`、`{{BASE_URL}}`。
     */
    val scriptParams: Map<String, String> = emptyMap(),
    /** 选择的厂商档案 id（见 [ProviderProfiles]）；null 表示未使用档案。 */
    val vendorProfileId: String? = null
) {
    /** 实际生效的模型：优先 selectedModel，其次 defaultModel。 */
    val effectiveModel: String
        get() = selectedModel.ifBlank { defaultModel }

    /**
     * 实际可用的 Key 列表。多 Key 模式开启且列表非空时用 [apiKeys]，否则退回单 [apiKey]，
     * 使「开关关闭」与「开着但没填」都能落到既有单 Key 行为上。
     */
    val effectiveApiKeys: List<ProviderKey>
        get() = if (multiKeyEnabled && apiKeys.any { it.value.isNotBlank() }) {
            apiKeys.filter { it.value.isNotBlank() }
        } else {
            listOf(ProviderKey(apiKey)).filter { it.value.isNotBlank() }
        }

    /** 是否可发起请求：已配置至少一个可用 Key，或免 Key 通道（本地运行时 / 钉扎的免费模型）允许空 Key。 */
    val hasUsableApiKey: Boolean get() = effectiveApiKeys.isNotEmpty() || allowsEmptyApiKey

    /**
     * 是否为钉扎的免费模型通道：厂商档案、Base URL 精确同源、模型锁定三者同时成立。
     * 只认档案 id 不够——baseUrl / 模型 / 请求头都可被编辑页、appControl 与备份改写，
     * 任一偏离预设即不再是免费通道，空 Key 不放行（填自备 Key 的普通供应商不受影响）。
     */
    val isPinnedFreeProvider: Boolean
        get() = isPinnedFreeProviderConfig(
            vendorProfileId = vendorProfileId,
            type = type,
            baseUrl = baseUrl,
            defaultModel = defaultModel,
            selectedModel = selectedModel,
            models = models,
            useFullUrl = useFullUrl,
            // 多 Key 关闭时条目不参与发送，其覆盖地址不算偏离；开启时任一条目
            // 改走别处即不再是钉扎通道（判定跟随实际取用的条目地址）。
            keyBaseUrls = if (multiKeyEnabled) apiKeys.map { it.baseUrl } else emptyList(),
            // aiapi 双通道：填了 Key（SVIP 等付费 Key）即付费通道，
            // 不再是钉扎免费条目，Key 与多模型原样保留；空 Key 才是免费。
            hasUsableKey = effectiveApiKeys.isNotEmpty()
        )

    /** 允许不填 API Key：本地免鉴权运行时（Ollama / LM Studio），或钉扎的免费模型通道。 */
    val allowsEmptyApiKey: Boolean
        get() = isPinnedFreeProvider ||
            isKeylessLocalProvider(baseUrl = effectiveBaseUrl(), name = name, id = id)

    /** 实际生效的切换状态码：留空回退默认集合。 */
    val effectiveKeySwitchStatusCodes: Set<Int>
        get() = keySwitchStatusCodes.filter { it in 100..599 }.toSet()
            .ifEmpty { DEFAULT_KEY_SWITCH_STATUS_CODES }

    /** 拉取模型列表 / 连通性测试等无会话上下文的请求用第一个可用 Key。 */
    val firstUsableApiKey: String get() = effectiveApiKeys.firstOrNull()?.value ?: ""

    /**
     * 指定 Key 实际使用的 Base URL：多 Key 模式下该 Key 自带覆盖优先，否则回落到提供商主地址。
     * [key] 缺省取首个可用 Key，供拉模型 / 测连通 / 余额等无会话上下文的旁路请求使用。
     */
    fun effectiveBaseUrl(key: String = firstUsableApiKey): String {
        val override = if (multiKeyEnabled) apiKeys.firstOrNull { it.value == key }?.baseUrl else null
        return override?.takeIf { it.isNotBlank() } ?: baseUrl
    }

    /**
     * 指定 Key 条目实际使用的 Base URL：条目自带覆盖优先，否则回落到提供商主地址。
     * 按条目取而不是按 Key 值取——同一条 Key 可以配多条中转，按值只会拿到第一条的地址。
     */
    fun effectiveBaseUrl(key: ProviderKey): String =
        key.baseUrl.takeIf { it.isNotBlank() } ?: baseUrl
}

/**
 * 多 Key 模式下的一条候选 Key：值 + 调度权重 + 可选的地址覆盖。
 *
 * [weight] 参与轮询调度：越大被分到的新会话越多；≤ 0 表示该 Key 暂不参与调度（保留但不选用）。
 * [baseUrl] 为该 Key 专用的 Base URL：填了就用它发请求（适配「不同 Key 走不同中转 / 反代」的场景），
 * 留空则沿用提供商自身的 [AIProviderConfig.baseUrl]。
 */
data class ProviderKey(
    val value: String,
    val weight: Int = DEFAULT_KEY_WEIGHT,
    val baseUrl: String = ""
) {
    /**
     * 条目在轮换与去重里的身份：Key 值 + 覆盖地址。同一条 Key 配不同中转是两个独立通道，
     * 只按值识别会把后一条吞掉，失败切换也只会一直落回第一条的地址。
     */
    val id: String get() = "$value\u0000$baseUrl"
}

/** 调度权重默认值与上限。 */
const val DEFAULT_KEY_WEIGHT: Int = 1
const val MAX_KEY_WEIGHT: Int = 1_000_000
const val DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS: Int = 0

/** 绝不包含空白的字段（API Key / URL / 代理主机）：连中间空白一并去掉。 */
private fun String.stripAllWhitespace(): String = filterNot { it.isWhitespace() }

/** 允许内部空格的字段（名称 / 模型名 / UA / 路径 / 代理账号）：去换行与制表符，再 trim 首尾。 */
private fun String.stripLineBreaks(): String =
    filterNot { it == '\n' || it == '\r' || it == '\t' }.trim()

/**
 * 清洗手填/粘贴的提供商配置。粘贴 API Key 常带入换行或首尾空格，直接拼进 Authorization
 * 头会被 OkHttp 拒绝（Unexpected char 0x0a in Authorization value）；baseUrl / 代理主机带空白则
 * 拼出非法 URL。写入与读取两侧各清洗一次，已存的脏数据不靠迁移也能恢复可用。
 */
fun AIProviderConfig.sanitized(): AIProviderConfig {
    val cleaned = sanitizedFields()
    // 存量账号供应商（旧登录落库、带账号令牌指向已删网关）：读/写两侧都改写为
    // 免费预设并清掉令牌，升级与旧备份还原都不会再把旧令牌发往旧网关。
    if (cleaned.isLegacyHuliGatewayProvider()) return cleaned.migratedFromLegacyHuliGateway()
    // 完整 URL / Responses / WebSocket 开关不算偏离：归一化时关掉即可，
    // 其余字段仍须满足钉扎。无档案但精确同源+免费模型+空 Key 的副本同样
    // 按免费通道收敛（并发/协议/鉴权头），防复制条目绕过并发 2；主地址带
    // userinfo/查询令牌时钉扎判定会失败，但免费主机+模型锁定已足够识别，
    // 按钉扎归一化收敛到预设原址，URL 令牌一并消失。
    val protocolCleaned = cleaned.copy(
        useFullUrl = false, useResponseApi = false, useResponseWebSocket = false
    )
    val pinned = protocolCleaned.isPinnedFreeProvider ||
        protocolCleaned.isFreeQuotaChannel() ||
        cleaned.isFreeGatewayHostWithPinnedModel()
    if (!pinned) {
        // aiapi 填 Key = 付费通道（SVIP 可调更多模型）：档案转自定义，
        // Key/多 Key/模型/鉴权头全部保留，不警告、不拦截、不清 Key。
        val hasKey = cleaned.effectiveApiKeys.isNotEmpty()
        if (hasKey && isFreeGatewayHost(cleaned.baseUrl)) {
            return if (cleaned.vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID) {
                cleaned.copy(vendorProfileId = null)
            } else {
                cleaned
            }
        }
        // 空 Key 且档案指向免费网关但模型/类型等已偏离钉扎时，鉴权类自定义头仍剥离，
        // 防止借免费条目把 Authorization 等凭据头带进请求；主机命中免费网关
        // （含带 userinfo/查询的变体）同样剥离并清掉 URL 内嵌凭据与 Key。
        return if (isFreeGatewayEndpoint(cleaned.vendorProfileId, cleaned.baseUrl) ||
            (cleaned.vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID &&
                isFreeGatewayHost(cleaned.baseUrl))
        ) {
            cleaned.copy(
                baseUrl = FREE_PROVIDER_BASE_URL,
                apiKey = "",
                multiKeyEnabled = false,
                apiKeys = emptyList(),
                customHeaders = stripAuthHeaders(cleaned.customHeaders),
                scriptParams = emptyMap(),
                dashboardScriptPath = "",
                // 免费/legacy 条目清代理整组：代理账号密码可能就是旧账号凭据，
                // 主机/端口残留也会让免费请求绕道旧代理。
                proxyEnabled = false,
                proxyHost = "",
                proxyPort = 0,
                proxyUsername = "",
                proxyPassword = ""
            )
        } else {
            cleaned
        }
    }
    // 钉扎免费通道归一化：Base URL 收敛到预设原址、关完整 URL 与
    // Responses/WebSocket 协议开关、剥离鉴权类自定义头、清掉一切
    // Key/脚本参数/面板脚本（免费通道无 Key，存量旧令牌与自填 Key 都不得
    // 随请求发往免费网关或进备份）、并发收敛到小值。
    return cleaned.copy(
        apiKey = "",
        multiKeyEnabled = false,
        apiKeys = emptyList(),
        baseUrl = FREE_PROVIDER_BASE_URL,
        useFullUrl = false,
        useResponseApi = false,
        useResponseWebSocket = false,
        dashboardScriptPath = "",
        customHeaders = stripAuthHeaders(cleaned.customHeaders),
        scriptParams = emptyMap(),
        proxyEnabled = false,
        proxyHost = "",
        proxyPort = 0,
        proxyUsername = "",
        proxyPassword = "",
        vendorProfileId = FREE_PROVIDER_PROFILE_ID,
        maxConcurrentRequests = freeConcurrencyLimit(cleaned.maxConcurrentRequests)
    )
}

private fun AIProviderConfig.sanitizedFields(): AIProviderConfig = copy(
    name = name.stripLineBreaks(),
    apiKey = apiKey.stripAllWhitespace(),
    apiKeys = apiKeys
        .map {
            it.copy(
                value = it.value.stripAllWhitespace(),
                weight = it.weight.coerceIn(0, MAX_KEY_WEIGHT),
                // Base URL 里不允许出现空白与 `|`：前者会拼出非法 URL，后者会破坏存储串的分段。
                baseUrl = it.baseUrl.stripAllWhitespace().filterNot { ch -> ch == '|' }
            )
        }
        .filter { it.value.isNotEmpty() }
        .distinctBy { it.id },
    keySwitchStatusCodes = keySwitchStatusCodes.filter { it in 100..599 }.distinct(),
    maxConcurrentRequests = maxConcurrentRequests.coerceAtLeast(0),
    baseUrl = baseUrl.stripAllWhitespace(),
    defaultModel = defaultModel.stripLineBreaks(),
    // models 为空但默认/选中还在时补回列表：保存不能把默认/选中模型丢掉
    // （delete_model 删最后一个模型时三者同空，不受影响）。
    models = models.map { it.stripLineBreaks() }.filter { it.isNotEmpty() }.distinct()
        .ifEmpty {
            listOf(defaultModel, selectedModel)
                .map { it.stripLineBreaks() }.filter { it.isNotEmpty() }.distinct()
        },
    selectedModel = selectedModel.stripLineBreaks(),
    dashboardScriptPath = dashboardScriptPath.stripLineBreaks(),
    customHeaders = customHeaders
        .mapKeys { (k, _) -> k.trim() }
        .mapValues { (_, v) -> v.stripLineBreaks() }
        .filterKeys { it.isNotEmpty() },
    proxyHost = proxyHost.stripAllWhitespace(),
    proxyUsername = proxyUsername.stripLineBreaks(),
    proxyPassword = proxyPassword.stripLineBreaks(),
    scriptParams = scriptParams
        .mapKeys { (k, _) -> k.trim() }
        .mapValues { (_, v) -> v.stripLineBreaks() }
        .filterKeys { it.isNotEmpty() },
    vendorProfileId = vendorProfileId?.trim()?.takeIf { it.isNotEmpty() }
)

enum class ProviderType {
    OPENAI, ANTHROPIC, GEMINI
}

private val KEYLESS_LOCAL_NAME_MARKERS = listOf("ollama", "lm studio", "lmstudio", "lm-studio")

/**
 * 本地免鉴权运行时（Ollama / LM Studio）允许空 API Key。
 * 通过名称/ID 标识或默认端口（11434 / 1234）识别；通用回环地址不代表免鉴权（本地测试服务器同样需要 Key）。
 */
fun isKeylessLocalProvider(baseUrl: String, name: String = "", id: String = ""): Boolean {
    val identity = "$name $id".lowercase()
    if (KEYLESS_LOCAL_NAME_MARKERS.any { identity.contains(it) }) return true
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return false
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
    if (uri != null) {
        if (uri.port == 11434 || uri.port == 1234) return true
    }
    val lower = trimmed.lowercase()
    return lower.contains(":11434") || lower.contains(":1234")
}

/** 免费模型预设的厂商档案 id（见 ProviderCatalog 首项）。 */
const val FREE_PROVIDER_PROFILE_ID: String = "hulicode"

/** 免费模型预设的 Base URL：自营免费网关，只暴露唯一免费模型。 */
const val FREE_PROVIDER_BASE_URL: String = "https://aiapi.huliaiya.icu"

/** 免费网关唯一模型 id。 */
const val FREE_PROVIDER_MODEL: String = "huli-free"

/** 免费通道默认/上限并发：小并发排队，避免单用户对无鉴权端点打出数倍请求量。 */
const val FREE_PROVIDER_MAX_CONCURRENT_REQUESTS: Int = 2

/** 内置免费供应商固定 id，同时是所有免费条目共享的并发 gate id（多条目共用一份并发 2）。 */
const val FREE_PROVIDER_GATE_ID: String = "builtin-free-model"

/** 免费通道并发清洗：0=不限/负数/过大一律压到上限，1..2 原样保留。 */
fun freeConcurrencyLimit(value: Int): Int =
    value.takeIf { it in 1..FREE_PROVIDER_MAX_CONCURRENT_REQUESTS }
        ?: FREE_PROVIDER_MAX_CONCURRENT_REQUESTS

/** 已删除的账号网关供应商 id（旧登录落库）。 */
const val LEGACY_HULI_GATEWAY_PROVIDER_ID: String = "huli-gateway"

/** 已删除的账号网关入口主机（自有域名 + workers.dev 双入口）。 */
private val LEGACY_HULI_GATEWAY_HOSTS = setOf(
    "gateway.huliaiya.icu",
    "huli-gateway.huli-1ec.workers.dev"
)

/**
 * 鉴权类请求头名（小写，精确匹配）：免费通道一律剥离，不许借自定义头塞凭据。
 * 只认确切的鉴权头名，不按 token/key 子串匹配，避免误伤 X-Token-Count、
 * X-Key-Id 等非鉴权头（误伤收窄）。
 */
private val AUTH_HEADER_NAMES = setOf(
    "authorization", "proxy-authorization", "x-api-key", "api-key", "apikey",
    "x-goog-api-key", "cookie", "set-cookie",
    "x-auth-token", "auth-token", "x-access-token", "access-token",
    "private-token", "x-session-token", "session-token"
)

/** 头值是否引用 Key 占位符（换个非鉴权头名塞 {{API_KEY}} 同样是带凭据）。 */
private fun headerValueReferencesApiKey(value: String): Boolean =
    value.contains("{{API_KEY}}") || value.contains("{{PROVIDER_API_KEY}}")

/** 剥离鉴权类自定义头（含引用 Key 占位符的任意头名），其余头原样保留。 */
fun stripAuthHeaders(headers: Map<String, String>): Map<String, String> =
    headers.filter { (name, value) ->
        name.trim().lowercase() !in AUTH_HEADER_NAMES &&
            !headerValueReferencesApiKey(value)
    }

/** 自定义头里是否带鉴权类凭据（含 {{API_KEY}} 占位符形态）。 */
fun hasAuthHeader(headers: Map<String, String>): Boolean =
    headers.any { (name, value) ->
        value.isNotBlank() &&
            (name.trim().lowercase() in AUTH_HEADER_NAMES ||
                headerValueReferencesApiKey(value))
    }

/** URL 查询/片段里算令牌的参数名（小写，精确匹配，避免误伤普通参数）。 */
private val URL_SECRET_PARAM_NAMES = setOf(
    "token", "access_token", "refresh_token", "id_token", "api_key", "apikey",
    "api-key", "key", "secret", "client_secret", "password", "passwd", "pwd",
    "auth", "authorization", "credential", "session", "session_id"
)

/**
 * URL 是否内嵌凭据：userinfo（user:pass@host）或密钥类查询/片段参数。
 * 存量旧令牌可能只藏在 URL 里而 apiKey 列为空，判定存量供应商时必须算令牌。
 */
fun urlHasEmbeddedCredential(url: String): Boolean {
    val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
    if (!uri.userInfo.isNullOrBlank()) return true
    val params = listOfNotNull(uri.rawQuery, uri.rawFragment)
        .joinToString("&")
    if (params.isBlank()) return false
    return params.split('&').any { pair ->
        val eq = pair.indexOf('=')
        if (eq <= 0) false
        else {
            val name = runCatching {
                java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
            }.getOrDefault(pair.substring(0, eq)).trim().lowercase()
            name in URL_SECRET_PARAM_NAMES && pair.substring(eq + 1).isNotBlank()
        }
    }
}

/** 是否指向免费网关主机（https + 精确主机，不看 userinfo/查询/路径形态）。 */
fun isFreeGatewayHost(baseUrl: String): Boolean {
    val uri = runCatching { java.net.URI(baseUrl.trim()) }.getOrNull() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) &&
        uri.host.equals("aiapi.huliaiya.icu", ignoreCase = true)
}

/**
 * 主机免费网关 + 模型锁定（URL 带令牌/路径变体时仍识别为免费条目）。
 * 档案可被旧备份/编辑改掉，不要求档案仍在，否则改掉档案就能把
 * 旧令牌留在免费地址上。
 */
private fun AIProviderConfig.isFreeGatewayHostWithPinnedModel(): Boolean {
    if (type != ProviderType.OPENAI || !isFreeGatewayHost(baseUrl)) return false
    // 填 Key 即付费通道，不按免费条目收敛清 Key。
    if (apiKey.isNotBlank() || apiKeys.any { it.value.isNotBlank() }) return false
    val named = listOf(defaultModel, selectedModel) + models
    if (named.none { it.trim() == FREE_PROVIDER_MODEL }) return false
    if (named.any { it.isNotBlank() && it.trim() != FREE_PROVIDER_MODEL }) return false
    return apiKeys.all { it.baseUrl.isBlank() || isFreeGatewayHost(it.baseUrl) }
}

/**
 * 多 Key 存储串（每行 value|weight[|baseUrl]）里各条的覆盖地址。
 * 备份/迁移侧只有存储串没有领域对象，靠它把覆盖地址纳入存量判定，
 * 避免主地址已改、覆盖地址仍指旧网关时旧令牌继续外发。
 */
fun providerKeyBaseUrlsFromStorage(raw: String): List<String> =
    raw.lineSequence().mapNotNull { line ->
        val parts = line.trim().split('|')
        parts.lastOrNull()?.trim()?.takeIf {
            parts.size >= 3 &&
                (it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("https://", ignoreCase = true))
        }
    }.toList()

private fun urlHost(baseUrl: String): String? =
    runCatching { java.net.URI(baseUrl.trim()).host?.lowercase() }.getOrNull()

/**
 * Base URL 是否与免费预设精确同源：https、主机完全一致、端口缺省/443、
 * 无 userinfo/查询/片段，路径只允许根或 /v1（适配器拼路径的两种等价形态）。
 * 子域名、仿冒后缀、明文 http、带凭据的 URL 一律不算。
 */
fun isExactFreeGatewayBaseUrl(baseUrl: String): Boolean {
    val uri = runCatching { java.net.URI(baseUrl.trim()) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (!uri.host.equals("aiapi.huliaiya.icu", ignoreCase = true)) return false
    if (uri.port != -1 && uri.port != 443) return false
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) return false
    return uri.path.isNullOrEmpty() || uri.path == "/" || uri.path == "/v1" || uri.path == "/v1/"
}

/** 档案 + Base URL 是否指向免费网关（不看模型，用于鉴权头剥离等端点级防护）。 */
fun isFreeGatewayEndpoint(vendorProfileId: String?, baseUrl: String): Boolean =
    vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID && isExactFreeGatewayBaseUrl(baseUrl)

/**
 * 钉扎判定（配置字段版）：档案 hulicode + OpenAI 协议 + Base URL 精确同源
 * （空 Base URL 视为预设原址，保存/装配时由 [sanitized] 归一化填回）+
 * 模型锁定 huli-free（默认/选中/列表任一出现其它模型即偏离；全空不算锁定）+
 * 未开完整 URL + 多 Key 条目没有指向别处的地址覆盖。
 */
fun isPinnedFreeProviderConfig(
    vendorProfileId: String?,
    type: ProviderType,
    baseUrl: String,
    defaultModel: String,
    selectedModel: String,
    models: List<String>,
    useFullUrl: Boolean = false,
    keyBaseUrls: List<String> = emptyList(),
    hasUsableKey: Boolean = false
): Boolean {
    if (hasUsableKey) return false
    if (vendorProfileId?.trim() != FREE_PROVIDER_PROFILE_ID) return false
    if (type != ProviderType.OPENAI || useFullUrl) return false
    if (baseUrl.isNotBlank() && !isExactFreeGatewayBaseUrl(baseUrl)) return false
    val named = listOf(defaultModel, selectedModel) + models
    if (named.none { it.trim() == FREE_PROVIDER_MODEL }) return false
    if (named.any { it.isNotBlank() && it.trim() != FREE_PROVIDER_MODEL }) return false
    return keyBaseUrls.all { it.isBlank() || isExactFreeGatewayBaseUrl(it) }
}

/**
 * 钉扎判定（端点版，供拉模型/测连通等只拿到端点字段的旁路请求用）：
 * [model] 非空时必须正是免费模型；拉模型列表无模型上下文时传空串，
 * 此时靠档案 + 精确同源放行，返回的模型列表不改变已保存配置的锁定。
 */
fun isPinnedFreeEndpoint(
    vendorProfileId: String?,
    type: ProviderType,
    baseUrl: String,
    model: String = "",
    useFullUrl: Boolean = false,
    apiKey: String = ""
): Boolean =
    apiKey.isBlank() &&
        type == ProviderType.OPENAI && !useFullUrl &&
        isFreeGatewayEndpoint(vendorProfileId, baseUrl) &&
        (model.isBlank() || model.trim() == FREE_PROVIDER_MODEL)

/**
 * 编辑页付费 Key 警告判定：aiapi 是双通道网关——空 Key 走免费模型，
 * 填 Key（SVIP 等）走付费通道可调更多模型，Key 本就是发给该网关的，
 * 不再警告、不拦截。保留函数供旧调用方兼容，恒不警告。
 */
@Suppress("UNUSED_PARAMETER")
fun freeGatewayPaidKeyWarningNeeded(
    vendorProfileId: String?,
    baseUrl: String,
    multiKeyEnabled: Boolean,
    apiKey: String,
    apiKeys: List<ProviderKey>,
    customHeaders: Map<String, String> = emptyMap()
): Boolean = false

/** 编辑页是否展示免费通道说明（免填 Key）：端点实际指向免费网关时才展示。 */
fun isFreeGatewayEditorEndpoint(vendorProfileId: String?, baseUrl: String): Boolean =
    isExactFreeGatewayBaseUrl(baseUrl) ||
        (baseUrl.isBlank() && vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID)

/** 是否指向已删除的账号网关主机（精确主机匹配，不认子域名/仿冒后缀）。 */
fun isLegacyHuliGatewayHost(baseUrl: String): Boolean =
    urlHost(baseUrl) in LEGACY_HULI_GATEWAY_HOSTS

/**
 * 存量账号供应商识别（清洗/备份/迁移共用同一判定，避免各处口径漂移）：
 * 带令牌且满足任一——主地址或任一多 Key 覆盖地址指向旧网关主机、
 * 或 id 是旧登录落库 id。令牌形态包括 API Key / 多 Key 值 / 鉴权类自定义头 / 脚本参数
 * （scriptParams 非空即按带旧令牌算，面板脚本参数里可能驻留账号令牌）/
 * 代理密码 / 主地址与覆盖地址的 userinfo、查询令牌（[hasToken] 由调用方汇总，
 * URL 内嵌凭据在本函数内补算）。无令牌的同名条目不强制改写。
 *
 * 旧 id 不再因「档案已改 hulicode + 地址已改免费网关」而豁免：部分迁移/
 * 旧备份可能只改了档案与地址却留着旧令牌，豁免会让旧令牌随免费条目
 * 继续驻留、导出与外发。迁移后的免费条目再填 Key 会被清掉——免费通道
 * 本就无 Key，要用自备 Key 请新建普通供应商。
 */
fun isLegacyHuliGatewayProvider(
    id: String,
    baseUrl: String,
    hasToken: Boolean,
    vendorProfileId: String? = null,
    keyBaseUrls: List<String> = emptyList()
): Boolean {
    val token = hasToken || urlHasEmbeddedCredential(baseUrl) ||
        keyBaseUrls.any { urlHasEmbeddedCredential(it) }
    if (!token) return false
    if (isLegacyHuliGatewayHost(baseUrl)) return true
    if (keyBaseUrls.any { isLegacyHuliGatewayHost(it) }) return true
    return id.trim() == LEGACY_HULI_GATEWAY_PROVIDER_ID
}

private fun AIProviderConfig.isLegacyHuliGatewayProvider(): Boolean =
    isLegacyHuliGatewayProvider(
        id = id,
        baseUrl = baseUrl,
        hasToken = apiKey.isNotBlank() ||
            apiKeys.any { it.value.isNotBlank() } ||
            hasAuthHeader(customHeaders) ||
            scriptParams.isNotEmpty() ||
            proxyPassword.isNotBlank(),
        vendorProfileId = vendorProfileId,
        keyBaseUrls = apiKeys.map { it.baseUrl }
    )

/** 存量账号供应商改写为免费预设：保留 id/排序/启用/代理，清令牌与可带凭据的附带字段。 */
private fun AIProviderConfig.migratedFromLegacyHuliGateway(): AIProviderConfig = copy(
    name = "免费模型",
    type = ProviderType.OPENAI,
    apiKey = "",
    multiKeyEnabled = false,
    apiKeys = emptyList(),
    keySwitchStatusCodes = emptyList(),
    maxConcurrentRequests = FREE_PROVIDER_MAX_CONCURRENT_REQUESTS,
    baseUrl = FREE_PROVIDER_BASE_URL,
    defaultModel = FREE_PROVIDER_MODEL,
    models = listOf(FREE_PROVIDER_MODEL),
    selectedModel = FREE_PROVIDER_MODEL,
    useFullUrl = false,
    useResponseApi = false,
    useResponseWebSocket = false,
    dashboardScriptPath = "",
    customHeaders = emptyMap(),
    // 代理凭据一并清：旧账号条目的代理账号/密码可能就是账号凭据，
    // 改写为免费预设后不得继续驻留或随备份导出。
    proxyEnabled = false,
    proxyHost = "",
    proxyPort = 0,
    proxyUsername = "",
    proxyPassword = "",
    scriptParams = emptyMap(),
    vendorProfileId = FREE_PROVIDER_PROFILE_ID
)

/**
 * 内置免费模型供应商识别（端点级）：档案 hulicode 且 Base URL 与免费网关精确同源；
 * 未带档案时只认精确同源地址。空 Key 放行不靠这个判定，靠 [AIProviderConfig.isPinnedFreeProvider]
 * 的档案+同源+模型三重钉扎。
 */
fun isBuiltinFreeProvider(baseUrl: String, vendorProfileId: String? = null): Boolean =
    if (vendorProfileId == null) {
        isExactFreeGatewayBaseUrl(baseUrl)
    } else {
        isFreeGatewayEndpoint(vendorProfileId, baseUrl)
    }

/**
 * 该条目是否抑制内置免费条目注入：内置 id、免费档案（哪怕已停用或
 * Base URL/模型被改坏）、精确同源地址任一成立即抑制，避免停用/改坏后
 * 旁边又冒出一份新的内置条目。用户把条目改成自备供应商（换档案且换
 * 地址）后不再抑制，内置入口恢复。
 */
fun AIProviderConfig.suppressesBuiltinFreeProvider(): Boolean {
    if (id == FREE_PROVIDER_GATE_ID) return true
    // 填 Key 的 aiapi 条目是付费通道，与内置免费条目并存，不抑制注入。
    if (effectiveApiKeys.isNotEmpty()) return false
    if (vendorProfileId?.trim() == FREE_PROVIDER_PROFILE_ID) return true
    if (hasAuthHeader(customHeaders)) return false
    if (!isExactFreeGatewayBaseUrl(baseUrl)) return false
    val named = listOf(defaultModel, selectedModel) + models
    return named.none { it.isNotBlank() && it.trim() != FREE_PROVIDER_MODEL }
}

/** 免费网关生成端点路径（完整 URL 形态计数用）：只认这几条生成路径。 */
private val FREE_GATEWAY_GENERATION_PATHS = setOf(
    "", "/", "/v1", "/v1/",
    "/v1/chat/completions", "/v1/responses", "/v1/images/generations"
)

/**
 * 一次实际发送是否走免费额度通道（计数口径）：模型正是免费模型、
 * https 精确同源（主机完全一致、端口缺省/443、无 userinfo/查询/片段）、
 * 且没有自备凭据（API Key 为空、无鉴权类自定义头）。自备 Key 打同一
 * 主机、明文 http、非 443 端口、带 userinfo 的地址都不计数、不受限。
 * [baseUrl] 可以是 Base URL，也可以是完整生成端点 URL。
 */
fun isFreeQuotaRequest(
    baseUrl: String,
    model: String,
    apiKey: String = "",
    customHeaders: Map<String, String> = emptyMap()
): Boolean {
    if (model.trim() != FREE_PROVIDER_MODEL) return false
    if (apiKey.isNotBlank() || hasAuthHeader(customHeaders)) return false
    val uri = runCatching { java.net.URI(baseUrl.trim()) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (!uri.host.equals("aiapi.huliaiya.icu", ignoreCase = true)) return false
    if (uri.port != -1 && uri.port != 443) return false
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) return false
    return (uri.path ?: "") in FREE_GATEWAY_GENERATION_PATHS
}

/**
 * 配置级免费额度通道：OpenAI 协议、精确同源、模型锁定免费模型、
 * 无可用 Key、无鉴权头（不看档案——复制出的无档案条目同样收敛）。
 */
fun AIProviderConfig.isFreeQuotaChannel(): Boolean {
    if (type != ProviderType.OPENAI) return false
    if (!isExactFreeGatewayBaseUrl(baseUrl)) return false
    val named = listOf(defaultModel, selectedModel) + models
    if (named.none { it.trim() == FREE_PROVIDER_MODEL }) return false
    if (named.any { it.isNotBlank() && it.trim() != FREE_PROVIDER_MODEL }) return false
    if (multiKeyEnabled && apiKeys.any { it.value.isNotBlank() }) return false
    return apiKey.isBlank() && !hasAuthHeader(customHeaders)
}

/** 是否按免费通道并发收敛：钉扎条目，或无档案的免费额度通道副本。 */
fun AIProviderConfig.isFreeConcurrencyChannel(): Boolean =
    isPinnedFreeProvider || isFreeQuotaChannel()

/** 并发 gate id：免费条目（无论几条、id 是什么）共用一份 gate，其余按自身 id。 */
fun AIProviderConfig.concurrencyGateId(): String =
    if (isFreeConcurrencyChannel()) FREE_PROVIDER_GATE_ID else id

/** 实际生效并发上限：免费通道压到 1..2，其余原样（0=不限，负数归 0）。 */
fun AIProviderConfig.effectiveMaxConcurrentRequests(): Int =
    if (isFreeConcurrencyChannel()) {
        freeConcurrencyLimit(maxConcurrentRequests)
    } else {
        maxConcurrentRequests.coerceAtLeast(0)
    }

/**
 * 字段版免费并发通道判定（备份 DTO/Entity 等拿不到完整配置时用）：
 * 钉扎配置，或精确同源+模型锁定免费模型+无可用 Key 的副本。
 * 自备 Key 打同一主机但模型/档案不钉扎的普通条目不算。
 */
fun isFreeConcurrencyChannelFields(
    vendorProfileId: String?,
    type: ProviderType,
    baseUrl: String,
    defaultModel: String,
    selectedModel: String,
    models: List<String>,
    hasUsableKey: Boolean,
    useFullUrl: Boolean = false,
    keyBaseUrls: List<String> = emptyList()
): Boolean {
    if (isPinnedFreeProviderConfig(
            vendorProfileId, type, baseUrl, defaultModel, selectedModel,
            models, useFullUrl, keyBaseUrls
        )
    ) {
        return true
    }
    if (type != ProviderType.OPENAI || hasUsableKey) return false
    if (!isExactFreeGatewayBaseUrl(baseUrl)) return false
    val named = listOf(defaultModel, selectedModel) + models
    return named.any { it.trim() == FREE_PROVIDER_MODEL } &&
        named.none { it.isNotBlank() && it.trim() != FREE_PROVIDER_MODEL }
}

/** 非空 Key 才生成 Authorization 头；空 Key（本地免鉴权）返回 null，由调用方省略该头。 */
fun bearerAuthorization(apiKey: String): String? =
    apiKey.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

/** 默认触发多 Key 自动切换的 HTTP 状态码：鉴权（401）、计费/额度（402）、权限（403）、限流（429）。 */
val DEFAULT_KEY_SWITCH_STATUS_CODES: Set<Int> = setOf(401, 402, 403, 429)

enum class KeyRotationStrategy {
    /** 顺序：始终用第一个未冷却的 Key，只有连续失败达阈值才前移。 */
    SEQUENTIAL,

    /** 轮询：新会话轮流分配起始 Key；同一会话内仍粘住同一个 Key 以保住服务端 prompt 缓存。 */
    ROUND_ROBIN
}

fun defaultProviderApiPath(type: ProviderType): String = when (type) {
    ProviderType.ANTHROPIC -> "v1/messages"
    ProviderType.GEMINI -> "v1beta"
    else -> "v1/chat/completions"
}
