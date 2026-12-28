package com.hulicode.feature.settings.domain.service

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.LocalPolicyException
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.feature.agent.domain.provider.model.AIProviderConfig
import com.hulicode.feature.agent.domain.provider.model.ProviderType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Huli 公益站网关地址占位：网关 Worker 部署后填入正式域名（形如 https://gateway.example.com，
 * 不要带路径与结尾斜杠）。为空时公益站账号登录入口显示「尚未开通」，不发起任何请求。
 */
const val DEFAULT_HULI_GATEWAY_URL = "https://huli-gateway.huli-1ec.workers.dev"

/** 自有域名入口：已绑定生效且健康检查正常，排第一（workers.dev 在部分移动网络会被重置）。 */
const val HULI_GATEWAY_CUSTOM_URL = "https://gateway.huliaiya.icu"

/** 兼容旧命名：workers.dev 作兜底入口。 */
const val HULI_GATEWAY_FALLBACK_URL = DEFAULT_HULI_GATEWAY_URL

/** 公益站账号登录落库的供应商固定 id：重复登录更新同一条配置，不产生重复供应商。 */
const val HULI_GATEWAY_PROVIDER_ID = "huli-gateway"

/** 旧公益站预设地址：手动按预设添加的供应商也按公益站账号配置对待（备份不带令牌）。 */
const val HULI_LEGACY_PUBLIC_BASE_URL = "https://aiapi.huliaiya.icu"

/**
 * 是否公益站账号供应商（固定 id，或 Base URL 指向网关 / 旧预设地址）。
 * 这类配置的 apiKey 是账号令牌：备份导出一律剥离、导入一律清空，需重新登录。
 */
fun isHuliGatewayProviderIdentity(id: String, baseUrl: String): Boolean {
    if (id.trim().equals(HULI_GATEWAY_PROVIDER_ID, ignoreCase = true)) return true
    // 按主机名判定，URL 变体（大小写/默认端口/http/尾点/任意路径/userinfo）
    // 不能绕过备份剥离：令牌只要指向公益站主机就按账号令牌对待。
    val host = HuliGatewayClient.gatewayHost(baseUrl) ?: return false
    return host in setOfNotNull(
        HuliGatewayClient.gatewayHost(DEFAULT_HULI_GATEWAY_URL),
        HuliGatewayClient.gatewayHost(HULI_GATEWAY_CUSTOM_URL),
        HuliGatewayClient.gatewayHost(HULI_LEGACY_PUBLIC_BASE_URL)
    )
}

/** 网关账号信息（account 字段）。email / avatarUrl 可能为空。 */
data class HuliGatewayAccount(
    val id: String,
    val displayName: String,
    val email: String,
    val avatarUrl: String,
    val provider: String,
    // 是否已绑定 GitHub：服务端 github_bound/github_id 优先，旧响应按 provider 推断。
    val githubBound: Boolean = provider.equals("github", ignoreCase = true),
    // 是否已绑定邮箱（可用邮箱验证码登录本账号）：服务端 email_bound 优先；
    // 旧响应无此字段时按 provider=email 或已有邮箱推断。GitHub 账号若服务端
    // 明确 email_bound=false，即使带 GitHub 已验证邮箱也会显示「绑定邮箱」入口。
    val emailBound: Boolean = provider.equals("email", ignoreCase = true) || email.isNotBlank()
)

/**
 * 今日额度（quota 字段）：次数与 token 两组。resetAt 为服务端原始 ISO 文本
 * （重置通知排程用），展示走 [localizedResetAt] 转本机时区，不直接展示 UTC。
 * token 字段旧网关可能缺失，为 0 时 UI 不展示 token 行。
 */
data class HuliGatewayQuota(
    val dailyLimit: Int,
    val usedToday: Int,
    val remaining: Int,
    val resetAt: String,
    val dailyTokenLimit: Long = 0L,
    val tokensUsedToday: Long = 0L,
    val tokensRemaining: Long = 0L
) {
    /** reset_at 本地化展示（本机时区 yyyy-MM-dd HH:mm）；解析失败回退原文。 */
    fun localizedResetAt(
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.getDefault()
    ): String = HuliGatewayClient.formatResetAtLocal(resetAt, timeZone, locale)
}

/** 登录成功返回的账号令牌会话：token 即写入供应商 apiKey 的凭据。 */
data class HuliGatewaySession(
    val token: String,
    val expiresAt: String,
    val account: HuliGatewayAccount,
    // 普通 GitHub 登录未自动合并的提示：已验证邮箱已有邮箱账号时网关带
    // bind_hint {type,email,suggested_action,message}，引导走绑定两步确认。
    val bindHintEmail: String = "",
    val bindHintMessage: String = "",
    // 本次登录是否新建账号（GitHub/邮箱首登建号）；UI 据此提示
    // 「账号已创建」并引导绑定另一种登录方式。
    val isNewAccount: Boolean = false,
    // 网关 bind_suggestion：建议下一步绑定的方式（"github"/"email"，
    // 两边都已绑或旧网关无此字段为空串）。
    val bindSuggestion: String = ""
)

/**
 * 公开状态（GET /auth/config，未鉴权）：登录页打开时先拉，
 * 注册关闭/模型关闭/维护时提前显示横幅。旧网关无此接口时
 * 拉取失败，UI 按未知处理（不显示横幅，错误仍走服务端报错）。
 */
data class HuliGatewayPublicConfig(
    val registrationEnabled: Boolean = true,
    val chatEnabled: Boolean = true,
    val modelsEnabled: Boolean = true,
    val emailLoginEnabled: Boolean = true,
    val githubLoginEnabled: Boolean = true
)

/** 已登录态查询结果：账号 + 今日额度（quota 可能缺失）。 */
data class HuliGatewayMe(
    val account: HuliGatewayAccount,
    val quota: HuliGatewayQuota?
)

/** 双向绑定的方向：邮箱账号绑 GitHub，或 GitHub 账号绑邮箱。 */
enum class HuliBindKind { GITHUB, EMAIL }

/**
 * 合并保留方向选项（网关 preview.keep_options）：有对方既有账号时用户必须选
 * 保留哪个账号（keep_account_id），邮箱冲突时保留账号的邮箱即合并后登录邮箱。
 * [newTokenIssued] 表示保留对方账号时当前令牌随被合并账号撤销、确认响应带新令牌。
 * 不合并、保持两账号独立由 UI 取消（auth/bind/cancel）完成。
 */
data class HuliBindKeepOption(
    val accountId: String,
    val isCurrentAccount: Boolean,
    val resultingEmail: String = "",
    val newTokenIssued: Boolean = false
)

/** 绑定预览里单个账号的用量；字段缺失为 null，UI 只展示服务端给出的项。 */
data class HuliBindUsage(
    val todayRequests: Long? = null,
    val todayTokens: Long? = null,
    val totalRequests: Long? = null,
    val totalTokens: Long? = null
) {
    val isEmpty: Boolean
        get() = todayRequests == null && todayTokens == null &&
            totalRequests == null && totalTokens == null
}

/**
 * 绑定两步确认的第一步预览：当前账号 / 对方既有账号 / 合并后今日用量、
 * 邮箱冲突与保留方向选项。用户看过预览并选定保留账号后才发 confirm
 * （带 [bindId] + keep_account_id）。[completedResult] 非空表示发起接口
 * 直接返回最终结果（已绑同一账号幂等成功，或旧网关一步绑定响应），无需确认。
 */
data class HuliBindPreview(
    val kind: HuliBindKind,
    val bindId: String? = null,
    val currentAccount: HuliGatewayAccount? = null,
    val otherAccount: HuliGatewayAccount? = null,
    val currentUsage: HuliBindUsage? = null,
    val otherUsage: HuliBindUsage? = null,
    val mergedUsage: HuliBindUsage? = null,
    val willMerge: Boolean = false,
    val alreadyBound: Boolean = false,
    val emailConflict: Boolean = false,
    val requiresKeepChoice: Boolean = false,
    val keepOptions: List<HuliBindKeepOption> = emptyList(),
    val currentEmail: String = "",
    val otherEmail: String = "",
    val expiresAt: String = "",
    val completedResult: HuliGatewayBindResult? = null
) {
    /** 两边邮箱不一致时 UI 提示邮箱冲突，保留账号的选择决定合并后登录邮箱。 */
    val hasEmailConflict: Boolean
        get() = emailConflict ||
            (currentEmail.isNotBlank() && otherEmail.isNotBlank() &&
                !currentEmail.equals(otherEmail, ignoreCase = true))
}

/**
 * 绑定确认结果：[account] 为绑定后的主账号（含 github_bound / email_bound）。
 * [merged] 表示对方既有账号已并入主账号（用量相加、其令牌已撤销）；
 * [alreadyBound] 表示此前已绑同一对方账号（幂等成功）。
 * [token] 仅保留对方账号时下发（当前令牌已随被合并账号撤销，须替换保存）；
 * 不下发时调用方保留当前令牌、不得覆盖。
 */
data class HuliGatewayBindResult(
    val account: HuliGatewayAccount,
    val merged: Boolean,
    val alreadyBound: Boolean,
    val token: String? = null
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
    val httpStatus: Int = 0,
    /** 服务端 Retry-After 秒数（发码冷却倒计时用）；无此头为 0。 */
    val retryAfterSeconds: Int = 0
) : Exception(message)

/** 发码结果：[cooldownSeconds] 为按钮应倒计时的秒数（服务端冷却口径）。 */
data class HuliEmailCodeRequestResult(
    val cooldownSeconds: Int,
    /** 绑邮箱时目标已是当前账号邮箱的已完成结果；登录发码恒 null。 */
    val alreadyBoundResult: HuliGatewayBindResult? = null,
    /**
     * 本次请求是否确认已发码。撞冷却（email_code_cooldown）时为 false：
     * 冷却只说明该邮箱刚请求过，邮件可能随后发送失败，用户被锁 60 秒
     * 却没收到码——此时绝不能报「已发送」，只能提示如未收到等冷却后重试。
     */
    val sentConfirmed: Boolean = true
)

/**
 * 幂等 request_id 的稳定缓存：同一逻辑请求（同邮箱+验证码的验码/绑邮箱）
 * 在 TTL 内复用同一 request_id，外层整轮重试、用户连点、弹层重开都认
 * 同一请求，网关重放返回同一结果，不再重复建绑邮箱待确认单、也不再
 * 因每次新 request_id 多签令牌（TOKEN_MAX_ACTIVE 调高时旧令牌不被撤销，
 * 多签会留下多张有效令牌）。键只存哈希，不落明文邮箱/验证码/令牌。
 */
internal class StableRequestIds(
    private val ttlMs: Long = 10 * 60 * 1000L,
    private val maxEntries: Int = 16
) {
    private val entries = LinkedHashMap<String, Pair<String, Long>>()

    @Synchronized
    fun idFor(key: String, nowMs: Long = System.currentTimeMillis()): String {
        val hashed = sha256Hex(key)
        entries.entries.removeAll { nowMs - it.value.second >= ttlMs }
        entries[hashed]?.let { return it.first }
        val id = java.util.UUID.randomUUID().toString()
        entries[hashed] = id to nowMs
        while (entries.size > maxEntries) {
            entries.remove(entries.keys.first())
        }
        return id
    }

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * Huli 公益站网关客户端：GitHub 设备码 / 邮箱验证码登录换账号令牌，再拉模型组装供应商。
 *
 * 网关契约（错误统一为 error 对象，含 message / type / code）：
 * - POST auth/github、auth/email/verify 返回 token + account；普通登录不自动合并账号，
 *   合并只发生在已登录账号主动发起的双向绑定里。
 * - 双向绑定两步确认（均带 Bearer 当前账号令牌）：
 *   POST auth/bind/github {"github_token"} / POST auth/bind/email {"email","code"}
 *   只建待确认单并返回 {bind_id, expires_at, preview}（两账号今日用量、合并后
 *   封顶用量、email_conflict、keep_options），不绑定不合并；已绑同一对方时
 *   直接返回 already_bound。用户确认后 POST auth/bind/confirm
 *   {"bind_id","keep_account_id"} 才合并（有对方账号时 keep_account_id 必填，
 *   邮箱冲突由保留账号决定合并后邮箱），用量相加封顶、被合并账号令牌撤销；
 *   保留当前账号时响应无 token、当前令牌继续有效，保留对方账号时响应带新
 *   token 须替换保存。取消走 POST auth/bind/cancel {"bind_id"}。
 *   完成态判定严格：无 preview 时仅 status=already_bound/confirmed 或
 *   already_bound/merged=true 才算已完成，其余（版本错位/未知形态）抛
 *   gateway_invalid_response，绝不假成功清绑定提示。
 * - POST auth/bind/email/request 带 Bearer 向目标邮箱发绑邮箱验证码；
 *   POST auth/email/request 发送登录邮箱验证码（邮件未配置时 501）。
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

    /** 最近一次成功连通的网关入口；登录落库供应商时用它，避免把死入口写进配置。 */
    @Volatile
    var lastSuccessfulBaseUrl: String? = null
        private set

    /**
     * GitHub 设备码请求下一次先试的线路下标：成功记住该线路，失败推进
     * 到下一条。轮询单次只发一个请求（见 [pollGitHubDeviceToken]），
     * 靠外层轮询间隔 + 这里推进线路实现换线，而不是一次轮询内连发。
     */
    @Volatile
    private var githubRouteIndex: Int = 0

    /** 最近一次成功连通 GitHub 的线路：换公益站令牌时优先走同一条已验证线路。 */
    @Volatile
    private var lastSuccessfulGitHubRouteIndex: Int? = null

    /**
     * 网关入口×线路组合的起始偏移：严格非幂等请求单次只试一个组合，
     * 失败后推进偏移，外层整轮重试自动换入口/线路，而不是在同一条
     * 被重置的线路上反复撞。成功时记住该组合，下次优先走它。
     */
    @Volatile
    private var gatewayAttemptOffset: Int = 0

    /** 用 GitHub access token 换公益站账号令牌。 */
    suspend fun githubLogin(githubToken: String): HuliGatewaySession {
        val body = JsonObject().apply { addProperty("github_token", githubToken) }
        // 按幂等重试全线路：GitHub access token 可重复使用，响应丢失后
        // 重试签发的新令牌会撤销那张没拿到的令牌，最终到手的一定有效。
        // 旧口径只重试「确定未发出」，移动网络在 TLS 后连接重置不算
        // 未发出，第一条线路一重置就整轮失败、外层重试还走同一条，
        // 表现为授权成功后一直「网络连接不稳定」。
        return parseSession(
            postJson("auth/github", body, idempotent = true, readTimeoutSeconds = 60)
        )
    }

    /**
     * 绑定 GitHub 第一步：带当前账号令牌 + GitHub access token 调
     * auth/bind/github，网关只建待确认单并返回合并预览，不绑定不合并。
     * 已绑同一 GitHub 时直接返回已完成结果（completedResult）。
     */
    suspend fun previewBindGithub(
        currentToken: String,
        githubToken: String,
        currentAccount: HuliGatewayAccount? = null
    ): HuliBindPreview {
        val body = JsonObject().apply { addProperty("github_token", githubToken) }
        return parseBindPreview(
            HuliBindKind.GITHUB,
            // 非幂等：每次发起都建一张待确认单，只重试确定未发出的错误。
            postJson(
                "auth/bind/github", body, currentToken,
                retryOnlyIfNotSent = true, readTimeoutSeconds = 60
            ),
            currentAccount
        ).also { invalidateMeCache(currentToken, it.completedResult?.token) }
    }

    /**
     * 绑邮箱发码：带当前账号令牌调 auth/bind/email/request。
     * 目标邮箱就是当前账号邮箱时网关直接返回 already_bound，此时返回已完成结果；
     * 正常发码返回 null，之后用验证码走 [previewBindEmail]。
     */
    suspend fun requestBindEmailCode(
        currentToken: String,
        email: String
    ): HuliEmailCodeRequestResult {
        val body = JsonObject().apply { addProperty("email", email.trim()) }
        val text = try {
            // 发码按幂等重试全入口/线路：响应丢失后重试撞 60 秒冷却
            // 说明刚请求过（见下方 catch 的未确认口径），不再因
            // 一次连接重置就报网络不稳定逼用户反复点。
            postJson(
                "auth/bind/email/request", body, currentToken,
                idempotent = true
            )
        } catch (e: HuliGatewayException) {
            // 同登录发码：撞冷却只说明刚请求过，邮件可能随后失败，
            // 按未确认处理（不报已发送），倒计时取服务端 Retry-After。
            if (isEmailCodeCooldown(e)) {
                return HuliEmailCodeRequestResult(
                    cooldownSeconds = e.retryAfterSeconds.takeIf { it > 0 } ?: 60,
                    sentConfirmed = false
                )
            }
            throw e
        }
        val obj = runCatching {
            com.google.gson.JsonParser.parseString(text).asJsonObject
        }.getOrNull() ?: throw HuliGatewayException("gateway_invalid_response")
        val alreadyBound = runCatching { obj.get("already_bound")?.asBoolean }
            .getOrNull() == true ||
            runCatching { obj.get("status")?.asString }.getOrNull() == "already_bound"
        if (alreadyBound) {
            return HuliEmailCodeRequestResult(
                cooldownSeconds = 0,
                alreadyBoundResult = parseBindResult(text)
            )
        }
        val ok = runCatching { obj.get("ok")?.asBoolean }.getOrNull() == true ||
            runCatching { obj.get("sent")?.asBoolean }.getOrNull() == true ||
            runCatching { obj.get("status")?.asString }.getOrNull() in setOf("sent", "code_sent", "ok")
        if (!ok) throw HuliGatewayException("gateway_invalid_response")
        return HuliEmailCodeRequestResult(
            cooldownSeconds = parseCooldownSeconds(text)
        )
    }

    /**
     * 绑定邮箱第一步（GitHub 账号绑邮箱）：带当前账号令牌 + 邮箱验证码调
     * auth/bind/email，只建待确认单并返回合并预览，不绑定不合并。
     */
    suspend fun previewBindEmail(
        currentToken: String,
        email: String,
        code: String,
        currentAccount: HuliGatewayAccount? = null
    ): HuliBindPreview {
        val body = JsonObject().apply {
            addProperty("email", email.trim())
            addProperty("code", code.trim())
            // 幂等重放凭据：同账号+邮箱+验证码在 TTL 内复用同一
            // request_id（外层重试/连点/弹层重开同口径），网关认同一
            // 请求返回同一待确认单，不重复建单（见 StableRequestIds）。
            addProperty(
                "request_id",
                stableRequestIds.idFor(
                    "bind-email|${currentToken}|${email.trim().lowercase()}|${code.trim()}"
                )
            )
        }
        return parseBindPreview(
            HuliBindKind.EMAIL,
            postJson(
                "auth/bind/email", body, currentToken,
                idempotent = true
            ),
            currentAccount
        ).also { invalidateMeCache(currentToken, it.completedResult?.token) }
    }

    /**
     * 绑定第二步确认：用户看过预览并选定保留账号后调 auth/bind/confirm。
     * 有对方既有账号时 [keepAccountId] 必填（邮箱冲突由保留账号决定合并后邮箱）；
     * 保留对方账号时响应带新 token 须替换保存，无 token 时保留当前令牌。
     * 成功后清 me 缓存，资料/额度须重新拉取。
     */
    suspend fun confirmBind(
        currentToken: String,
        preview: HuliBindPreview,
        keepAccountId: String?
    ): HuliGatewayBindResult {
        preview.completedResult?.let { return it }
        val bindId = preview.bindId?.takeIf { it.isNotBlank() }
            ?: throw HuliGatewayException("gateway_invalid_response")
        if (preview.requiresKeepChoice &&
            (preview.keepOptions.isEmpty() || keepAccountId !in preview.keepOptions.map { it.accountId })) {
            throw HuliGatewayException("invalid_keep_account")
        }
        val body = buildBindConfirmBody(bindId, keepAccountId)
        // 非幂等：合并成功但响应丢失时无差别重试只会撞 409 且丢新令牌，
        // 只重试确定未发出（DNS/连接/握手失败）的错误，见 postJson。
        return parseBindResult(
            postJson("auth/bind/confirm", body, currentToken, retryOnlyIfNotSent = true)
        ).also { invalidateMeCache(currentToken, it.token) }
    }

    /** 取消待确认绑定：未确认不合并，取消后该单不可再确认。 */
    suspend fun cancelBind(currentToken: String, preview: HuliBindPreview) {
        val bindId = preview.bindId?.takeIf { it.isNotBlank() } ?: return
        val body = JsonObject().apply { addProperty("bind_id", bindId) }
        postJson("auth/bind/cancel", body, currentToken, idempotent = true)
    }

    private fun invalidateMeCache(currentToken: String, newToken: String?) {
        synchronized(ME_CACHE) {
            ME_CACHE.remove(cacheKey(currentToken))
            newToken?.let { ME_CACHE.remove(cacheKey(it)) }
        }
    }

    /**
     * 发送邮箱验证码，返回按钮倒计时秒数（服务端冷却口径）；
     * 网关未配置邮件服务时抛带服务端 message 的 [HuliGatewayException]。
     */
    suspend fun requestEmailCode(email: String): HuliEmailCodeRequestResult {
        val body = JsonObject().apply { addProperty("email", email.trim()) }
        // 发码请求响应丢失后自动重试会撞上 60 秒冷却（email_code_cooldown）：
        // 只说明该邮箱刚请求过，邮件可能随后发送失败（用户被锁 60 秒却
        // 没收到码），故按未确认返回让 UI 如实提示，不报已发送；用户仍可
        // 先填可能已收到的码。全局/IP/小时限流是 email_rate_limited，
        // 本次并未发码，必须如实报错。
        val text = try {
            // 发码按幂等重试全入口/线路（见 requestBindEmailCode）。
            postJson("auth/email/request", body, idempotent = true)
        } catch (e: HuliGatewayException) {
            if (isEmailCodeCooldown(e)) {
                return HuliEmailCodeRequestResult(
                    cooldownSeconds = e.retryAfterSeconds.takeIf { it > 0 } ?: 60,
                    sentConfirmed = false
                )
            }
            throw e
        }
        if (text.isNotBlank()) {
            val obj = runCatching { com.google.gson.JsonParser.parseString(text).asJsonObject }.getOrNull()
                ?: throw HuliGatewayException("gateway_invalid_response")
            val ok = runCatching { obj.get("ok")?.asBoolean }.getOrNull() == true ||
                runCatching { obj.get("sent")?.asBoolean }.getOrNull() == true ||
                runCatching { obj.get("status")?.asString }.getOrNull() in setOf("sent", "code_sent", "ok")
            if (!ok && obj.size() > 0) throw HuliGatewayException("gateway_invalid_response")
        }
        return HuliEmailCodeRequestResult(cooldownSeconds = parseCooldownSeconds(text))
    }

    /** 用邮箱 + 验证码换公益站账号令牌。 */
    suspend fun verifyEmail(email: String, code: String): HuliGatewaySession {
        val body = JsonObject().apply {
            addProperty("email", email.trim())
            addProperty("code", code.trim())
            // 幂等重放凭据：同邮箱+验证码在 TTL 内复用同一 request_id
            // （全入口/线路重试、外层整轮重试、连点、弹层重开同口径），
            // 网关消费时落其哈希；响应回程被重置时重试认同一请求重新
            // 签发（新令牌撤销旧的），不再一次重置就报网络不稳定、码
            // 还被烧掉，也不再因换 request_id 多签令牌。
            addProperty(
                "request_id",
                stableRequestIds.idFor(
                    "verify-email|${email.trim().lowercase()}|${code.trim()}"
                )
            )
        }
        return parseSession(
            postJson("auth/email/verify", body, idempotent = true)
        )
    }

    /**
     * 查询已登录账号与今日额度；令牌失效时抛异常，UI 据此回落到未登录态。
     * 首页与设置页账号入口、登录弹层都会查 me，60 秒内同令牌复用缓存，
     * 避免切 tab/开弹层重复请求；手动刷新额度传 [forceRefresh]。
     */
    suspend fun me(token: String, forceRefresh: Boolean = false): HuliGatewayMe {
        if (!forceRefresh) {
            synchronized(ME_CACHE) {
                ME_CACHE[cacheKey(token)]?.takeIf {
                    System.currentTimeMillis() - it.first < ME_CACHE_TTL_MS
                }?.let { return it.second }
            }
        }
        val result = parseMe(getJson("auth/me", token))
        synchronized(ME_CACHE) { if (ME_CACHE.size >= 4) ME_CACHE.clear(); ME_CACHE[cacheKey(token)] = System.currentTimeMillis() to result }
        return result
    }

    /** 修改显示名字（服务端保存，换设备登录也生效）；成功后清 me 缓存。 */
    suspend fun updateDisplayName(token: String, displayName: String): HuliGatewayAccount {
        val body = JsonObject().apply { addProperty("display_name", displayName.trim()) }
        val result = parseMe(postJson("auth/profile", body, token, idempotent = true))
        synchronized(ME_CACHE) { ME_CACHE.remove(cacheKey(token)) }
        return result.account
    }

    /** 注销账号令牌（服务端失效）；本地清 apiKey 由调用方在成功或失败后都执行。 */
    suspend fun logout(token: String) {
        synchronized(ME_CACHE) { ME_CACHE.remove(cacheKey(token)) }
        postJson("auth/logout", JsonObject(), token, idempotent = true)
    }

    /** 拉取网关可用模型 id 列表（OpenAI 风格 data 数组）。 */
    suspend fun fetchModelIds(token: String): List<String> =
        parseModelIds(getJson("v1/models", token))

    /**
     * 拉取公开状态（注册/模型/维护开关，未鉴权）：登录页打开时提前
     * 显示横幅。失败由调用方按未知处理，不阻断登录。
     */
    suspend fun fetchPublicConfig(): HuliGatewayPublicConfig =
        parsePublicConfig(getJson("auth/config"))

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
            .header("User-Agent", "hulicode-android")
            .post(form)
            .build()
        // 申请设备码可有限重试换线路（每条线路至多一次）。
        executeText(req, maxAttempts = GITHUB_DEVICE_CODE_MAX_ATTEMPTS)
            .let { parseGitHubDeviceCode(it) }
    }

    /**
     * 轮询 GitHub 设备码授权状态；成功时返回 GitHub access token。
     * 单次只发一个请求：重试节奏由调用方外层轮询按 interval 控制，
     * 一次轮询内连发会撞 GitHub slow_down/限流，成功响应丢失时重发
     * 还可能重复兑换。网络失败抛异常，调用方等下一轮再 poll，
     * 下一轮自动换一条线路（见 githubRouteIndex）。
     */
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
            .header("User-Agent", "hulicode-android")
                .post(form)
                .build()
            parseGitHubPollResult(
                executeText(req, maxAttempts = GITHUB_POLL_MAX_ATTEMPTS)
            )
        }

    private suspend fun postJson(
        path: String,
        body: JsonObject,
        token: String? = null,
        idempotent: Boolean = false,
        retryOnlyIfNotSent: Boolean = false,
        readTimeoutSeconds: Long = 20
    ): String =
        withContext(Dispatchers.IO) {
            executeGateway(idempotent, retryOnlyIfNotSent, readTimeoutSeconds) { base ->
                Request.Builder()
                    .url("$base/$path")
                    .header("Accept", "application/json")
                    .header("User-Agent", "hulicode-android")
                    .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()
            }
        }

    private suspend fun getJson(path: String, token: String? = null): String =
        withContext(Dispatchers.IO) {
            executeGateway(idempotent = true, retryOnlyIfNotSent = false, readTimeoutSeconds = 20) { base ->
                Request.Builder()
                    .url("$base/$path")
                    .header("Accept", "application/json")
                    .header("User-Agent", "hulicode-android")
                    .apply {
                        if (!token.isNullOrBlank()) {
                            header("Authorization", "Bearer $token")
                        }
                    }
                    .build()
            }
        }

    /**
     * 执行网关请求：多入口多线路兜底。workers.dev 在部分移动网络会被重置，
     * 故自有域名与 workers.dev 两入口轮换；每入口依次试配置代理、配置代理
     * 仅 IPv4（移动 IPv6 路由坏时常见重置）、直连仅 IPv4、直连。已配置
     * 代理时绝不静默直连兜底（会暴露源 IP、绕过用户代理意图），只试
     * 两条代理线路，失败如实报错。
     * 业务错误（4xx/邮件失败等）不换线，只有瞬时网络错误与 502/503/504 换线重试。
     *
     * [retryOnlyIfNotSent] 用于一切非幂等请求（登录、发码、验码、绑定
     * 发起/确认）：只在确定请求未发出时才换入口/线路重试（DNS、连接、
     * TLS 握手失败，见 [isDefinitelyNotSentError]）；已收到 HTTP 响应
     * （含 502/503/504）、连接重置/读超时等「可能已处理」的情况一律
     * 不重试，避免合并已完成却报 409、验证码已消费却报无效、登录令牌
     * 被重试撤销。协程取消会 cancel 在途 OkHttp call，重试等待走可
     * 取消的 delay，不再 Thread.sleep 硬等。
     */
    private suspend fun executeGateway(
        idempotent: Boolean,
        retryOnlyIfNotSent: Boolean,
        readTimeoutSeconds: Long,
        build: (String) -> Request
    ): String {
        val bases = gatewayBaseUrls(gatewayUrl)
        // 任一入口命中已配置代理就不走直连线路（保守取并集，防某入口
        // 在 NO_PROXY 名单内时把另一入口的请求也直连暴露源 IP）。
        val allRoutes = routesFor(
            proxyConfigured = bases.any { isProxyConfiguredFor(it) }
        )
        // GitHub 授权刚走通的线路大概率也能到网关：优先它，避免先在
        // 已知不通的代理/直连线路上逐个超时，等很久才报网络不稳定。
        val preferred = lastSuccessfulGitHubRouteIndex
        val routes = if (preferred == null) allRoutes else
            List(allRoutes.size) { allRoutes[(preferred + it) % allRoutes.size] }
        val maxAttempts = if (idempotent) MAX_NETWORK_ATTEMPTS else MAX_LOGIN_ATTEMPTS
        val startOffset = gatewayAttemptOffset
        var attempt = 0
        var lastError: Exception? = null
        while (attempt < maxAttempts) {
            currentCoroutineContext().ensureActive()
            val combo = startOffset + attempt
            val base = bases[combo % bases.size]
            val route = routes[(combo / bases.size) % routes.size]
            attempt++
            try {
                return executeCancellable(clientFor(route, readTimeoutSeconds).newCall(build(base))) { resp ->
                    val text = readBounded(resp)
                    val retryAfter = resp.header("Retry-After")?.toIntOrNull() ?: 0
                    if (!resp.isSuccessful) {
                        throw parseGatewayError(text, resp.code, retryAfter)
                    }
                    parseGatewayErrorOrNull(text, resp.code, retryAfter)?.let { throw it }
                    lastSuccessfulBaseUrl = base
                    gatewayAttemptOffset = combo
                    text
                }
            } catch (e: HuliGatewayException) {
                lastError = e
                // 非幂等严格模式：服务端/CDN 已响应，请求可能已处理，不重试。
                if (retryOnlyIfNotSent || !isRetryableGatewayStatus(e) ||
                    attempt >= maxAttempts
                ) {
                    // 推进组合偏移：外层整轮重试换入口/线路，不撞同一条。
                    gatewayAttemptOffset = combo + 1
                    throw e
                }
                delay(retryDelayMs(attempt))
            } catch (e: java.io.IOException) {
                lastError = e
                val retryable = if (retryOnlyIfNotSent) {
                    isDefinitelyNotSentError(e)
                } else {
                    isTransientNetworkError(e)
                }
                if (!retryable || attempt >= maxAttempts) {
                    gatewayAttemptOffset = combo + 1
                    throw networkError(e)
                }
                runCatching { clientFor(route).connectionPool.evictAll() }
                delay(retryDelayMs(attempt))
            }
        }
        throw (lastError as? HuliGatewayException)
            ?: networkError(lastError as? java.io.IOException ?: java.io.IOException("gateway_network_error"))
    }

    /**
     * 执行 OkHttp call 并消费响应，协程取消时 cancel 在途 call
     * （含读响应体阶段），把 cancel 引起的 IOException 还原为
     * [CancellationException]，不误报网络错误、也不触发重试。
     */
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun <T> executeCancellable(
        call: okhttp3.Call,
        block: (okhttp3.Response) -> T
    ): T {
        val job = currentCoroutineContext()[Job]
        // Job 无 invokeOnCancellation（那是 CancellableContinuation 的）：
        // 用 invokeOnCompletion(onCancelling=true)，开始取消时立即
        // cancel 在途 call（普通 invokeOnCompletion 要等 Job 完成，
        // 而协程正阻塞在 execute 上，永远等不到）。
        val handle = job?.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause is CancellationException) call.cancel()
        }
        try {
            val result = call.execute().use(block)
            currentCoroutineContext().ensureActive()
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (job?.isCancelled == true) {
                throw CancellationException("gateway request cancelled")
                    .apply { initCause(e) }
            }
            throw e
        } finally {
            handle?.dispose()
        }
    }

    private fun readBounded(resp: okhttp3.Response): String {
        val body = resp.body ?: return ""
        val bytes = body.byteStream().readNBytes(1_048_577)
        if (bytes.size > 1_048_576) throw HuliGatewayException("gateway_response_too_large")
        return String(bytes, Charsets.UTF_8)
    }

    /**
     * GitHub 设备码请求多线路兜底（github.com 直连常被重置）。
     * [maxAttempts] 由调用方定：申请设备码有限重试换线路，轮询为 1
     * （单次只发一个请求，节奏归外层轮询）。成功记住线路、失败推进
     * 到下一条，单次轮询失败后下一轮自动换线。
     */
    private suspend fun executeText(req: Request, maxAttempts: Int): String {
        // 同网关请求：已配置代理时不静默直连 GitHub 暴露源 IP。
        val routes = routesFor(
            proxyConfigured = isProxyConfiguredFor(req.url.toString())
        )
        // 每条可用线路至多试一次（配代理时只有两条代理线路）。
        val attemptLimit = minOf(maxAttempts, routes.size)
        var attempt = 0
        while (attempt < attemptLimit) {
            currentCoroutineContext().ensureActive()
            val routeIndex = githubRouteIndex % routes.size
            val route = routes[routeIndex]
            attempt++
            try {
                val text = executeCancellable(clientFor(route).newCall(req)) { resp ->
                    val body = readBounded(resp)
                    // GitHub 5xx/429/限流 403 常返回 HTML：当瞬时错误处理，
                    // 不能把 HTML 喂给 JSON 解析后直接判登录失败。申请时
                    // 换线路重试；轮询时抛给外层等下一轮（不连发）。
                    if (isRetryableGitHubHttpStatus(resp.code, body)) {
                        throw java.io.IOException("github_http_${resp.code} connection reset")
                    }
                    body
                }
                githubRouteIndex = routeIndex
                lastSuccessfulGitHubRouteIndex = routeIndex
                return text
            } catch (e: java.io.IOException) {
                githubRouteIndex = (routeIndex + 1) % routes.size
                if (!isTransientNetworkError(e) || attempt >= attemptLimit) {
                    throw networkError(e)
                }
                runCatching { clientFor(route).connectionPool.evictAll() }
                delay(retryDelayMs(attempt))
            }
        }
        throw networkError(java.io.IOException("gateway_network_error"))
    }

    private fun networkError(cause: java.io.IOException): HuliGatewayException =
        HuliGatewayException(
            message = NETWORK_ERROR_CODE,
            code = NETWORK_ERROR_CODE
        ).apply { initCause(cause) }

    companion object {
        /** 验码/绑邮箱幂等 request_id 稳定缓存（进程级，跨客户端实例复用）。 */
        internal val stableRequestIds = StableRequestIds()

        /**
         * GitHub App hulicode-app 的 client_id（与凭据快速登录同一 App，设备码流无需 secret）。
         * 该 App 必须在设置里启用 Device Flow。
         */
        const val GITHUB_APP_CLIENT_ID = "Iv23lirqBv55N7kHJNZR"

        private const val GITHUB_DEVICE_CODE_URL = "https://github.com/login/device/code"
        private const val GITHUB_ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
        private const val GITHUB_DEVICE_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val ME_CACHE_TTL_MS = 60_000L

        const val NETWORK_ERROR_CODE = "gateway_network_error"
        private const val MAX_NETWORK_ATTEMPTS = 8
        private const val MAX_LOGIN_ATTEMPTS = 8

        /** GitHub 轮询单次只发一个请求，重试节奏归外层轮询 interval。 */
        internal const val GITHUB_POLL_MAX_ATTEMPTS = 1

        /** 申请 GitHub 设备码有限重试：四条线路各至多试一次。 */
        internal const val GITHUB_DEVICE_CODE_MAX_ATTEMPTS = 4
        private val NETWORK_RETRY_DELAYS_MS = longArrayOf(400L, 1_000L, 2_000L, 3_500L)

        internal fun retryDelayMs(failedAttempt: Int): Long =
            NETWORK_RETRY_DELAYS_MS[(failedAttempt - 1).coerceIn(0, NETWORK_RETRY_DELAYS_MS.lastIndex)]

        /** 网关/CDN 瞬时状态可重试；邮件发送失败等业务 502 不重试。 */
        internal fun isRetryableGatewayStatus(e: HuliGatewayException): Boolean =
            e.httpStatus in setOf(502, 503, 504) &&
                e.code != "mail_send_failed" &&
                // 服务端维护/未配置类 503 换线重试也无用，且会把明确的
                // 「服务维护中」拖成一分钟后才报的「网络不稳定」。
                e.code !in MAINTENANCE_ERROR_CODES

        /** 服务端维护/未就绪错误码：不重试，服务端 message 直接展示。 */
        internal val MAINTENANCE_ERROR_CODES = setOf(
            "migration_required", "gateway_not_ready",
            "github_audience_not_configured", "turnstile_misconfigured"
        )

        /**
         * 发码冷却：同邮箱 60 秒内刚请求过码。只认服务端专属 code
         * email_code_cooldown，且只作未确认处理（邮件可能随后失败）；
         * 全局/IP/小时限流是 email_rate_limited，本次并未发码，
         * 认它会误报已发送。
         */
        internal fun isEmailCodeCooldown(e: HuliGatewayException): Boolean =
            e.code == "email_code_cooldown"

        /**
         * 确定请求未发出的网络错误：DNS 解析失败、连接被拒/无路由、
         * 连接超时、TLS 握手失败——都发生在 HTTP 请求写出之前，换入口/
         * 线路重试不会重复执行非幂等操作。连接重置、流中断、读超时、
         * EOF 等「可能已发出并被处理」一律不算；本地策略与证书错误
         * 换线也无用，同样不重试。
         */
        internal fun isDefinitelyNotSentError(e: java.io.IOException): Boolean {
            if (e is LocalPolicyException) return false
            var current: Throwable? = e
            while (current != null) {
                if (current is java.security.cert.CertificateException) return false
                if (current is java.net.UnknownHostException ||
                    current is java.net.ConnectException ||
                    current is java.net.NoRouteToHostException ||
                    current is javax.net.ssl.SSLHandshakeException
                ) return true
                if (current is java.net.SocketTimeoutException &&
                    current.message?.lowercase()?.contains("connect") == true
                ) return true
                current = current.cause
            }
            return false
        }

        /** 瞬时网络错误判定：连接重置/超时/DNS/流中断可重试，本地策略与证书错误不可。 */
        internal fun isTransientNetworkError(e: java.io.IOException): Boolean {
            if (e is LocalPolicyException) return false
            if (e.cause is java.security.cert.CertificateException) return false
            if (e is java.net.SocketException ||
                e is java.net.SocketTimeoutException ||
                e is java.net.UnknownHostException ||
                e is java.io.EOFException ||
                e is java.net.ProtocolException
            ) return true
            val message = e.message?.lowercase().orEmpty()
            return message.contains("connection reset") ||
                message.contains("stream was reset") ||
                message.contains("unexpected end of stream") ||
                message.contains("connection closed") ||
                message.contains("broken pipe")
        }
        private fun cacheKey(token: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                .joinToString("") { "%02x".format(it) }
        private val ME_CACHE = mutableMapOf<String, Pair<Long, HuliGatewayMe>>()

        /** 提取 URL 主机名并规范化（小写、去尾点、IDN 转 ASCII）；解析不出返回 null。 */
        fun gatewayHost(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val host = runCatching { URI(withScheme).host }.getOrNull()
                ?: withScheme.substringAfter("://").substringBefore('/')
                    .substringAfterLast('@').substringBefore(':')
                    .takeIf { it.isNotBlank() }
                ?: return null
            val ascii = runCatching { java.net.IDN.toASCII(host) }.getOrDefault(host)
            return ascii.lowercase().trimEnd('.').takeIf { it.isNotBlank() }
        }

        internal enum class Route { CONFIGURED, CONFIGURED_IPV4, DIRECT_IPV4, DIRECT }

        /**
         * 线路列表：已配置代理时只走代理线路，绝不静默直连兜底暴露
         * 源 IP；未配置代理时配置线路本身即直连，再加 IPv4/直连兜底。
         */
        internal fun routesFor(proxyConfigured: Boolean): List<Route> =
            if (proxyConfigured) {
                listOf(Route.CONFIGURED, Route.CONFIGURED_IPV4)
            } else {
                listOf(
                    Route.CONFIGURED, Route.CONFIGURED_IPV4,
                    Route.DIRECT_IPV4, Route.DIRECT
                )
            }

        /** 目标地址是否命中已配置代理（全局或 provider 级，NO_PROXY 除外）。 */
        internal fun isProxyConfiguredFor(url: String): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            val proxies = runCatching { AppProxy.selector.select(uri) }
                .getOrNull() ?: return false
            return proxies.any { it.type() != java.net.Proxy.Type.DIRECT }
        }

        /**
         * 网关入口列表：自有域名第一（已绑定生效；workers.dev 在部分
         * 移动网络会被重置/拦截，先试它只会白等），workers.dev 兜底。
         * 自定义入口（非已知官方入口）只用它自己：请求带账号令牌/
         * GitHub 令牌/验证码，追加官方入口会在自定义入口失败后把本应
         * 只发给自定义入口的凭证跨源发给官方入口（反之亦然），一律不混。
         */
        internal fun gatewayBaseUrls(configured: String): List<String> {
            val primary = normalizeGatewayUrl(configured)
            if (primary.isEmpty()) return listOf(primary)
            val known = listOf(HULI_GATEWAY_CUSTOM_URL, DEFAULT_HULI_GATEWAY_URL)
            val all = if (primary in known) known else listOf(primary)
            return all.map { normalizeGatewayUrl(it) }.filter { it.isNotEmpty() }.distinct()
        }

        // OkHttp 4.12 的 Dns 是普通 Kotlin interface（非 fun interface），
        // 不能 SAM 构造，必须 object 实现。
        private val IPV4_DNS = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                val all = okhttp3.Dns.SYSTEM.lookup(hostname)
                val v4 = all.filterIsInstance<java.net.Inet4Address>()
                return if (v4.isNotEmpty()) v4 else all
            }
        }

        private fun buildClient(route: Route): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .addSensitiveRedirectProtection()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(8, TimeUnit.SECONDS)
                // 单次尝试总时长封顶：死线路快速失败换下一条，
                // 不让 8 次尝试在超时里拖到用户以为卡死。
                .callTimeout(30, TimeUnit.SECONDS)
                // 关 OkHttp 内部自动重发：重试口径由 executeGateway /
                // executeText 统一控制，非幂等请求不能被底层悄悄重发。
                .retryOnConnectionFailure(false)
                .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
                .followRedirects(false)
                .followSslRedirects(false)
            when (route) {
                Route.CONFIGURED -> builder
                    .proxySelector(AppProxy.selector)
                    .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                Route.CONFIGURED_IPV4 -> builder
                    .proxySelector(AppProxy.selector)
                    .proxyAuthenticator(AppProxy.okHttpAuthenticator)
                    .dns(IPV4_DNS)
                Route.DIRECT_IPV4 -> builder.proxy(java.net.Proxy.NO_PROXY).dns(IPV4_DNS)
                Route.DIRECT -> builder.proxy(java.net.Proxy.NO_PROXY)
            }
            return builder.build()
        }

        private val CLIENTS: Map<Route, OkHttpClient> by lazy {
            Route.entries.associateWith { buildClient(it) }
        }

        private fun clientFor(route: Route, readTimeoutSeconds: Long = 20): OkHttpClient {
            val base = CLIENTS.getValue(route)
            return if (readTimeoutSeconds == 20L) base else base.newBuilder()
                .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                // GitHub 换令牌网关要回源 GitHub（最长约 30 秒），
                // 总时长放宽到读超时 + 连接余量。
                .callTimeout(readTimeoutSeconds + 15, TimeUnit.SECONDS)
                .build()
        }

        /** GitHub 授权成功后换公益站令牌失败是否值得保留授权结果自动重试。 */
        internal fun isRetryableGitHubExchangeError(e: Exception): Boolean {
            val gateway = e as? HuliGatewayException ?: return false
            if (gateway.code in MAINTENANCE_ERROR_CODES) return false
            return gateway.code == NETWORK_ERROR_CODE ||
                gateway.code == "github_unavailable" ||
                gateway.httpStatus in setOf(502, 503, 504)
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
            if (parseAccount(obj.objectOrNull("account")).id.isBlank()) throw HuliGatewayException("gateway_invalid_response")
            val hint = obj.objectOrNull("bind_hint")
            return HuliGatewaySession(
                token = token,
                expiresAt = obj.stringOrEmpty("expires_at"),
                account = parseAccount(obj.objectOrNull("account")),
                bindHintEmail = hint?.stringOrEmpty("email").orEmpty(),
                bindHintMessage = hint?.stringOrEmpty("message").orEmpty(),
                isNewAccount = obj.booleanOrFalse("is_new_account"),
                // bind_suggestion 为 {kind,message} 对象（kind=github/email）；
                // 两边都绑时网关返回 null，Gson getAsJsonObject 对 JsonNull
                // 会抛 ClassCastException，必须走 objectOrNull。
                bindSuggestion = obj.objectOrNull("bind_suggestion")
                    ?.stringOrEmpty("kind").orEmpty()
                    .ifBlank { obj.stringOrEmpty("bind_suggestion") }
            )
        }

        /** 解析公开状态响应（/auth/config）；缺失字段按开放处理。 */
        fun parsePublicConfig(body: String): HuliGatewayPublicConfig {
            val obj = parseObject(body)
            fun flag(name: String): Boolean {
                val el = obj.get(name) ?: return true
                return if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) {
                    el.asBoolean
                } else {
                    true
                }
            }
            return HuliGatewayPublicConfig(
                registrationEnabled = flag("registration_enabled"),
                chatEnabled = flag("chat_enabled"),
                modelsEnabled = flag("models_enabled"),
                emailLoginEnabled = flag("email_login_enabled"),
                githubLoginEnabled = flag("github_login_enabled")
            )
        }

        /** 解析 auth/me 响应（account + quota，quota 可缺失）。 */
        fun parseMe(body: String): HuliGatewayMe {
            val obj = parseObject(body)
            val quotaObj = obj.getAsJsonObject("quota")
            val account = parseAccount(obj.getAsJsonObject("account"))
            // 空 account（id 缺失）是无效响应：当已登录展示会误判且污染缓存，
            // 按无效响应抛错，UI 回落缓存/未登录。
            if (account.id.isBlank()) throw HuliGatewayException("gateway_invalid_response")
            return HuliGatewayMe(
                account = account,
                quota = quotaObj?.let {
                    run {
                        val limit = it.intOrZero("daily_limit").coerceAtLeast(0)
                        val used = it.intOrZero("used_today").coerceIn(0, maxOf(limit, 0).takeIf { l -> l > 0 } ?: Int.MAX_VALUE)
                        val tLimit = (it.longOrNull("daily_token_limit") ?: 0L).coerceAtLeast(0)
                        val tUsed = (it.longOrNull("tokens_used_today") ?: 0L).coerceAtLeast(0)
                            .let { u -> if (tLimit > 0) u.coerceAtMost(tLimit) else u }
                        HuliGatewayQuota(
                            dailyLimit = limit, usedToday = used,
                            remaining = if (limit > 0) (limit - used).coerceAtLeast(0) else it.intOrZero("remaining").coerceAtLeast(0),
                            resetAt = it.stringOrEmpty("reset_at"),
                            dailyTokenLimit = tLimit, tokensUsedToday = tUsed,
                            tokensRemaining = if (tLimit > 0) (tLimit - tUsed).coerceAtLeast(0) else (it.longOrNull("tokens_remaining") ?: 0L).coerceAtLeast(0)
                        )
                    }
                }
            )
        }

        /**
         * 解析绑定发起响应。网关形态：{bind_id, expires_at, preview:{kind,
         * initiator:{account,usage_today}, other:{account,usage_today}|null,
         * target, email_conflict, requires_keep_choice, merged_usage_today,
         * keep_options:[{account_id,role,resulting_email,new_token_issued}]}}。
         * 无 preview 时仅明确完成态（status=already_bound/confirmed 或
         * already_bound/merged=true）识别为 [HuliBindPreview.completedResult]；
         * pending_confirmation 无 preview、未知形态一律抛异常，防假成功。
         */
        fun parseBindPreview(
            kind: HuliBindKind,
            body: String,
            currentAccount: HuliGatewayAccount? = null
        ): HuliBindPreview {
            val root = parseObject(body)
            val previewObj = root.getAsJsonObject("preview")
            if (previewObj == null) {
                if (!isBindCompletedResponse(root)) {
                    throw HuliGatewayException("gateway_invalid_response")
                }
                val result = parseBindResult(body)
                return HuliBindPreview(
                    kind = kind,
                    currentAccount = result.account,
                    alreadyBound = result.alreadyBound,
                    willMerge = result.merged,
                    currentEmail = result.account.email,
                    completedResult = result
                )
            }
            val initiatorObj = previewObj.getAsJsonObject("initiator")
            val otherObj = previewObj.getAsJsonObject("other")
            val current = initiatorObj?.getAsJsonObject("account")
                ?.let { parseAccount(it) }
                ?: root.getAsJsonObject("account")?.let { parseAccount(it) }
                ?: currentAccount
            val other = otherObj?.getAsJsonObject("account")?.let { parseAccount(it) }
            val targetObj = previewObj.getAsJsonObject("target")
            val otherEmail = other?.email?.takeIf { it.isNotBlank() }
                ?: targetObj?.stringOrEmpty("verified_email")?.takeIf { it.isNotBlank() }
                ?: targetObj?.stringOrEmpty("email").orEmpty()
            val keepOptions = previewObj.getAsJsonArray("keep_options")
                ?.mapNotNull { element ->
                    val obj = runCatching { element.asJsonObject }.getOrNull()
                        ?: return@mapNotNull null
                    val accountId = obj.stringOrEmpty("account_id")
                    if (accountId.isBlank()) return@mapNotNull null
                    HuliBindKeepOption(
                        accountId = accountId,
                        isCurrentAccount = obj.stringOrEmpty("role") == "initiator" ||
                            accountId == current?.id,
                        resultingEmail = obj.stringOrEmpty("resulting_email"),
                        newTokenIssued = obj.boolOrNull("new_token_issued") ?: false
                    )
                }.orEmpty()
            return HuliBindPreview(
                kind = kind,
                bindId = root.stringOrEmpty("bind_id").takeIf { it.isNotBlank() },
                currentAccount = current,
                otherAccount = other,
                currentUsage = initiatorObj?.getAsJsonObject("usage_today")
                    ?.let { parseBindUsage(it) }?.takeIf { !it.isEmpty },
                otherUsage = otherObj?.getAsJsonObject("usage_today")
                    ?.let { parseBindUsage(it) }?.takeIf { !it.isEmpty },
                mergedUsage = previewObj.getAsJsonObject("merged_usage_today")
                    ?.let { parseBindUsage(it) }?.takeIf { !it.isEmpty },
                willMerge = other != null,
                alreadyBound = root.boolOrNull("already_bound") ?: false,
                emailConflict = previewObj.boolOrNull("email_conflict") ?: false,
                requiresKeepChoice = previewObj.boolOrNull("requires_keep_choice")
                    ?: (other != null),
                keepOptions = keepOptions,
                currentEmail = current?.email.orEmpty(),
                otherEmail = otherEmail,
                expiresAt = root.stringOrEmpty("expires_at")
            )
        }

        /**
         * 解析绑定确认 / 已绑幂等 / 旧一步绑定响应：
         * {ok, merged, already_bound, account, token?}。token 仅保留对方账号时
         * 下发，缺失时调用方保留当前令牌，见 [effectiveBindToken]。
         */
        fun parseBindResult(body: String): HuliGatewayBindResult {
            val root = parseObject(body)
            val accountObj = root.getAsJsonObject("account")
                ?: throw HuliGatewayException("gateway_invalid_response")
            val parsedAccount = parseAccount(accountObj)
            if (parsedAccount.id.isBlank()) throw HuliGatewayException("gateway_invalid_response")
            return HuliGatewayBindResult(
                account = parsedAccount,
                merged = root.boolOrNull("merged") ?: false,
                alreadyBound = root.boolOrNull("already_bound") ?: false,
                token = root.stringOrEmpty("token").takeIf { it.isNotBlank() }
            )
        }

        /** 绑定响应是否明确完成态：status 或 already_bound/merged 标志。 */
        fun isBindCompletedResponse(root: JsonObject): Boolean {
            val status = root.stringOrEmpty("status")
            if (status == "already_bound" || status == "confirmed") return true
            if (status.isNotBlank()) return false
            return (root.boolOrNull("already_bound") ?: false) ||
                (root.boolOrNull("merged") ?: false)
        }

        /**
         * 头像白名单：仅 https + githubusercontent.com 及其子域名（无用户信息、
         * 标准端口）。污染的 avatar_url 指向内网/localhost 时一律拒绝下载。
         */
        fun isTrustedAvatarUrl(raw: String): Boolean {
            val parsed = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
            val host = parsed.host?.lowercase()?.trimEnd('.') ?: return false
            return parsed.scheme.equals("https", ignoreCase = true) &&
                (host == "githubusercontent.com" ||
                    host.endsWith(".githubusercontent.com")) &&
                parsed.userInfo == null &&
                (parsed.port == -1 || parsed.port == 443)
        }

        /** 不可信头像地址归一化为空串，UI 走本地头像/首字占位。 */
        fun sanitizeAvatarUrl(raw: String): String =
            raw.trim().takeIf { isTrustedAvatarUrl(it) }.orEmpty()

        /**
         * reset_at（ISO-8601 带时区或 epoch 秒/毫秒）转本机时区展示文本；
         * 解析失败回退原文，不展示裸 UTC 文本误导用户。
         */
        fun formatResetAtLocal(
            raw: String,
            timeZone: TimeZone = TimeZone.getDefault(),
            locale: Locale = Locale.getDefault()
        ): String {
            val text = raw.trim()
            if (text.isEmpty()) return text
            val epochMs = text.toLongOrNull()?.let {
                if (it in 1_000_000_000L..9_999_999_999L) it * 1000 else it
            }
            val date = epochMs?.let { Date(it) } ?: parseIsoDate(text, locale)
                ?: return text
            return SimpleDateFormat("yyyy-MM-dd HH:mm", locale)
                .apply { this.timeZone = timeZone }
                .format(date)
        }

        private fun parseIsoDate(text: String, locale: Locale): Date? {
            val normalized = when {
                text.endsWith("Z", ignoreCase = true) ->
                    text.dropLast(1) + "+00:00"
                else -> text
            }
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mmXXX"
            )
            for (pattern in patterns) {
                runCatching {
                    SimpleDateFormat(pattern, locale).apply {
                        isLenient = false
                    }.parse(normalized)
                }.getOrNull()?.let { return it }
            }
            return null
        }

        /** 绑定后生效的令牌：服务端下发新令牌才换，否则保留当前令牌不覆盖。 */
        fun effectiveBindToken(result: HuliGatewayBindResult, currentToken: String): String =
            result.token?.takeIf { it.isNotBlank() } ?: currentToken

        /** 组装 auth/bind/confirm 请求体：bind_id + 用户选定的保留账号。 */
        fun buildBindConfirmBody(bindId: String, keepAccountId: String?): JsonObject =
            JsonObject().apply {
                addProperty("bind_id", bindId)
                keepAccountId?.takeIf { it.isNotBlank() }
                    ?.let { addProperty("keep_account_id", it) }
            }

        private fun parseBindUsage(obj: JsonObject): HuliBindUsage = HuliBindUsage(
            // 网关 usage_today 为 {count, tokens}，均为今日用量。
            todayRequests = obj.longOrNull(
                "count", "used_today", "today_requests", "requests_today"
            ),
            todayTokens = obj.longOrNull(
                "tokens", "tokens_today", "today_tokens", "used_tokens_today"
            ),
            totalRequests = obj.longOrNull(
                "total_requests", "requests_total", "request_count"
            ),
            totalTokens = obj.longOrNull(
                "total_tokens", "tokens_total", "token_count"
            )
        )

        /** 解析 OpenAI 风格模型列表，取 data 数组中每项 id，去空白去重保序。 */
        fun parseModelIds(body: String): List<String> {
            val obj = parseObject(body)
            val data = obj.getAsJsonArray("data") ?: return emptyList()
            return data.mapNotNull { element ->
                runCatching { element.asJsonObject.stringOrEmpty("id") }.getOrNull()
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }

        /** 解析网关错误响应为异常；无 error.message 时回退到 HTTP 状态文本。 */
        fun parseGatewayError(
            body: String,
            httpStatus: Int,
            retryAfterSeconds: Int = 0
        ): HuliGatewayException =
            parseGatewayErrorOrNull(body, httpStatus, retryAfterSeconds)
                ?: HuliGatewayException(
                    "gateway_http_$httpStatus",
                    httpStatus = httpStatus,
                    retryAfterSeconds = retryAfterSeconds
                )

        /** 发码成功响应里的 cooldown_seconds；缺失/异常回退 60。 */
        internal fun parseCooldownSeconds(body: String): Int {
            val obj = runCatching { JsonParser.parseString(body).asJsonObject }
                .getOrNull() ?: return 60
            val seconds = runCatching {
                obj.get("cooldown_seconds")?.asInt
            }.getOrNull() ?: return 60
            return seconds.coerceIn(0, 600)
        }

        /** 响应带 error 对象时返回对应异常，否则 null（2xx 响应也可能带 error）。 */
        fun parseGatewayErrorOrNull(
            body: String,
            httpStatus: Int,
            retryAfterSeconds: Int = 0
        ): HuliGatewayException? {
            val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return null
            val error = obj.getAsJsonObject("error") ?: return null
            val message = error.stringOrEmpty("message")
            if (message.isBlank()) return null
            return HuliGatewayException(
                message = message,
                code = error.stringOrEmpty("code"),
                type = error.stringOrEmpty("type"),
                httpStatus = httpStatus,
                retryAfterSeconds = retryAfterSeconds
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

        /** GitHub 瞬时 HTTP 状态（5xx/429/非 JSON 的 403 限流页）可换线路重试。 */
        internal fun isRetryableGitHubHttpStatus(status: Int, body: String): Boolean {
            if (status == 429 || status >= 500) return true
            if (status == 403) {
                val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                // 带 error 字段的 JSON 是业务响应（如 slow_down），不重试；
                // HTML 限流/拦截页没有 error，按瞬时错误处理。
                return obj?.get("error") == null
            }
            return false
        }

        /** 解析 GitHub 设备码轮询响应。 */
        fun parseGitHubPollResult(body: String): HuliGitHubPollResult {
            // 非 JSON/空响应多为瞬时拦截页：降速继续轮询到设备码过期，
            // 不要一次异常就终止整个 GitHub 登录。
            val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return HuliGitHubPollResult.SlowDown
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
            val provider = obj.stringOrEmpty("provider")
            val boundElement = obj.get("github_bound")
            val githubBound = when {
                boundElement != null && !boundElement.isJsonNull ->
                    runCatching { boundElement.asBoolean }.getOrDefault(false)
                obj.get("github_id")?.let { !it.isJsonNull } == true -> true
                else -> provider.equals("github", ignoreCase = true)
            }
            val email = obj.stringOrEmpty("email")
            val emailBound = obj.boolOrNull("email_bound")
                ?: (provider.equals("email", ignoreCase = true) || email.isNotBlank())
            return HuliGatewayAccount(
                id = obj.stringOrEmpty("id"),
                displayName = obj.stringOrEmpty("display_name"),
                email = email,
                avatarUrl = sanitizeAvatarUrl(obj.stringOrEmpty("avatar_url")),
                provider = provider,
                githubBound = githubBound,
                emailBound = emailBound
            )
        }

        /** 子对象安全取法：缺失/JsonNull/非对象一律 null（getAsJsonObject 对 JsonNull 抛错）。 */
        private fun JsonObject.objectOrNull(key: String): JsonObject? {
            val element = get(key) ?: return null
            return if (element.isJsonObject) element.asJsonObject else null
        }

        private fun JsonObject.stringOrEmpty(key: String): String {
            val element = get(key) ?: return ""
            if (element.isJsonNull) return ""
            return runCatching { element.asString }.getOrDefault("")
        }

        private fun JsonObject.booleanOrFalse(key: String): Boolean {
            val element = get(key) ?: return false
            if (element.isJsonNull) return false
            return runCatching { element.asBoolean }.getOrDefault(false)
        }

        private fun JsonObject.intOrZero(key: String): Int {
            val element = get(key) ?: return 0
            if (element.isJsonNull) return 0
            return runCatching { element.asInt }.getOrDefault(0)
        }

        private fun JsonObject.boolOrNull(key: String): Boolean? {
            val element = get(key) ?: return null
            if (element.isJsonNull) return null
            return runCatching { element.asBoolean }.getOrNull()
        }

        private fun JsonObject.longOrNull(vararg keys: String): Long? =
            keys.firstNotNullOfOrNull { key ->
                val element = get(key)
                if (element == null || element.isJsonNull) {
                    null
                } else {
                    runCatching { element.asLong }.getOrNull()
                }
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
    providers.firstOrNull {
        it.id.trim().equals(HULI_GATEWAY_PROVIDER_ID, ignoreCase = true)
    }?.let { return it }
    // 自有域名与 workers.dev 同为网关入口：落库地址是自有域名时也要
    // 认出来，否则会误判未登录/新建重复供应商。
    val targets = listOf(
        gatewayUrl,
        HULI_GATEWAY_FALLBACK_URL,
        HULI_GATEWAY_CUSTOM_URL,
        legacyPublicBaseUrl
    ).mapNotNull { HuliGatewayClient.gatewayHost(it) }
        .toSet()
    if (targets.isEmpty()) return null
    return providers.firstOrNull {
        HuliGatewayClient.gatewayHost(it.baseUrl) in targets
    }
}

/**
 * 组装登录成功后落库的供应商配置：
 * - 已有公益站供应商时复用其 id 与其它设置（代理、请求头等），只更新令牌 / 地址 / 模型；
 * - 没有时新建固定 id 配置。名称用公益站名（已有配置保留用户改过的名称）。
 * - type 固定 OPENAI，apiKey 为账号令牌；default / selected 若仍在开放
 *   清单里保留用户原选择，被关闭/下线才回退第一个；清单为空（模型
 *   全关）时清空，不留悬空引用。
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
        // 账号令牌只放 apiKey：多 Key 列表清空，退出/备份不残留旧令牌副本。
        apiKeys = emptyList(),
        baseUrl = HuliGatewayClient.normalizeGatewayUrl(gatewayUrl),
        models = models,
        defaultModel = when {
            models.isEmpty() -> ""
            base.defaultModel in models -> base.defaultModel
            else -> firstModel.orEmpty()
        },
        selectedModel = when {
            models.isEmpty() -> ""
            base.selectedModel in models -> base.selectedModel
            else -> firstModel.orEmpty()
        },
        isEnabled = true,
        useFullUrl = false
    )
}
