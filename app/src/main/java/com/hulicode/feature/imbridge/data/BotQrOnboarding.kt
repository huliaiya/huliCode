package com.hulicode.feature.imbridge.data

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * 企业微信智能机器人 / 飞书应用的扫码创建。
 *
 * 两条都是平台自己的扫码开通流程，扫码确认后直接返回机器人凭据，
 * 不用去管理后台手抄 BotID / Secret 或 AppID / AppSecret：
 * - 企业微信：`work.weixin.qq.com/ai/qc/generate` 申请扫码会话，
 *   `query_result` 轮询，成功返回 `bot_info.botid/secret`（默认 API 模式长连接）。
 *   这是企业微信命令行工具同款的未公开接口，可能随平台调整；失败时仍可手填。
 *   二维码内容本身能取回 Secret，不要截图转发。
 * - 飞书：开放平台一键创建智能体应用的 OAuth 设备码流程
 *   （`accounts.feishu.cn/oauth/v1/app/registration`，与官方 SDK registerApp 同源），
 *   begin 返回验证链接渲染二维码，poll 返回 AppID / AppSecret 与创建者 open_id。
 *
 * scode / device_code / Secret 只在内存里流转，不落日志。
 */
data class BotQrCredential(
    val id: String,
    val secret: String,
    /** 飞书扫码创建者的 open_id（该应用下）；企业微信扫码不返回创建者，留空。 */
    val ownerId: String = ""
)

private const val WECOM_GENERATE_URL = "https://work.weixin.qq.com/ai/qc/generate"
private const val WECOM_QUERY_URL = "https://work.weixin.qq.com/ai/qc/query_result"
private const val WECOM_QR_TTL_MS = 5 * 60_000L
private const val WECOM_POLL_MS = 3_000L

private const val FEISHU_REGISTRATION_URL = "https://accounts.feishu.cn/oauth/v1/app/registration"
private const val LARK_REGISTRATION_URL = "https://accounts.larksuite.com/oauth/v1/app/registration"
private const val FEISHU_QR_MAX_TTL_MS = 10 * 60_000L
private const val BOT_QR_MAX_RESPONSE_BYTES = 64 * 1024

/**
 * 二维码链接只允许平台官方精确主机（不认子域名后缀），避免接口被
 * 劫持时把用户引到钓鱼页；带 userInfo/非 443 端口一律拒绝。
 * 注意扫码绑定弱点（平台流程固有）：二维码本身即凭据凭证，任何人
 * 扫码确认都会把其机器人/应用凭据返回给本机轮询方，截图转发等于
 * 转交凭据。缓解：短 TTL、只在本机内存轮询、界面明示勿截图转发、
 * 扫码页受禁止截屏保护；平台未提供设备绑定时无法根治。
 */
internal fun isTrustedBotQrUrl(url: String, allowedHosts: Set<String>): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.scheme != "https" || uri.userInfo != null) return false
    if (uri.port != -1 && uri.port != 443) return false
    val host = uri.host?.lowercase() ?: return false
    return host in allowedHosts
}

internal data class WecomQrSession(val scode: String, val authUrl: String)

internal fun parseWecomQrGenerate(text: String): WecomQrSession {
    val json = runCatching { JSONObject(text) }.getOrNull()
        ?: throw IOException("企业微信扫码接口响应不是合法 JSON")
    val data = json.optJSONObject("data")
    val scode = data?.optString("scode")?.trim().orEmpty()
    val authUrl = data?.optString("auth_url")?.trim().orEmpty()
    if (scode.isBlank() || authUrl.isBlank()) {
        val errmsg = json.optString("errmsg").trim()
        throw IOException(if (errmsg.isNotBlank()) "企业微信扫码申请失败：$errmsg" else "企业微信扫码申请失败，请改用手动填写")
    }
    if (!isTrustedBotQrUrl(authUrl, setOf("work.weixin.qq.com"))) {
        throw IOException("企业微信返回的扫码链接域名异常，已拒绝")
    }
    return WecomQrSession(scode, authUrl)
}

internal sealed interface WecomQrPoll {
    data object Pending : WecomQrPoll
    data class Done(val credential: BotQrCredential) : WecomQrPoll
    data class Failed(val message: String) : WecomQrPoll
}

internal fun parseWecomQrQuery(text: String): WecomQrPoll {
    val json = runCatching { JSONObject(text) }.getOrNull() ?: return WecomQrPoll.Pending
    val data = json.optJSONObject("data") ?: return WecomQrPoll.Pending
    val botInfo = data.optJSONObject("bot_info")
    val botId = botInfo?.optString("botid")?.trim().orEmpty()
    val secret = botInfo?.optString("secret")?.trim().orEmpty()
    if (botId.isNotBlank() && secret.isNotBlank()) {
        return WecomQrPoll.Done(BotQrCredential(botId, secret))
    }
    return when (data.optString("status").trim().lowercase()) {
        "", "init", "waiting", "pending", "scanned", "confirming" -> WecomQrPoll.Pending
        "success", "confirmed" -> WecomQrPoll.Failed("企业微信已确认但未返回机器人凭据，请重新扫码或手动填写")
        "expired", "expire", "timeout" -> WecomQrPoll.Failed("二维码已过期，请重新扫码")
        else -> WecomQrPoll.Failed("企业微信扫码创建失败，请重新扫码或手动填写")
    }
}

suspend fun createWecomBotWithQrcode(
    client: OkHttpClient,
    isActive: () -> Boolean,
    onQrcode: (String) -> Unit,
    onStatus: (String, String) -> Unit
): BotQrCredential? {
    val generateUrl = "$WECOM_GENERATE_URL?source=hulicode&sourceID=hulicode&plat=3"
    val session = parseWecomQrGenerate(getText(client, generateUrl))
    onQrcode(session.authUrl)
    onStatus("waiting", "用手机企业微信扫描二维码并确认创建智能机器人（5 分钟内有效）。二维码即凭据凭证，请勿截图转发；企业微信此为未公开接口，失效时可改手动填写")
    val deadline = System.currentTimeMillis() + WECOM_QR_TTL_MS
    var scannedNotified = false
    while (isActive() && System.currentTimeMillis() < deadline) {
        delay(WECOM_POLL_MS)
        if (!isActive()) return null
        val queryUrl = "$WECOM_QUERY_URL?scode=" + URLEncoder.encode(session.scode, "UTF-8")
        val text = try {
            getText(client, queryUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 网络抖动不终止扫码，等下一轮；到期由 deadline 兜底。
            imBoundaryLog("BotQrOnboarding", "企业微信扫码轮询失败，继续等待", e)
            continue
        }
        when (val poll = parseWecomQrQuery(text)) {
            is WecomQrPoll.Done -> return poll.credential
            is WecomQrPoll.Failed -> throw IOException(poll.message)
            WecomQrPoll.Pending -> {
                if (!scannedNotified && text.contains("scanned")) {
                    scannedNotified = true
                    onStatus("scanned", "已扫码，请在企业微信里确认创建")
                }
            }
        }
    }
    if (!isActive()) return null
    throw IOException("二维码已过期，请重新扫码")
}

internal data class FeishuQrSession(
    val deviceCode: String,
    val verificationUrl: String,
    val intervalSeconds: Long,
    val expiresInSeconds: Long
)

internal fun parseFeishuQrBegin(text: String): FeishuQrSession {
    val json = runCatching { JSONObject(text) }.getOrNull()
        ?: throw IOException("飞书扫码接口响应不是合法 JSON")
    val deviceCode = json.optString("device_code").trim()
    val url = json.optString("verification_uri_complete").trim()
        .ifBlank { json.optString("verification_uri").trim() }
    if (deviceCode.isBlank() || url.isBlank()) {
        val desc = json.optString("error_description").trim()
            .ifBlank { json.optString("error").trim() }
        throw IOException(if (desc.isNotBlank()) "飞书扫码申请失败：$desc" else "飞书扫码申请失败，请改用手动填写")
    }
    if (!isTrustedBotQrUrl(url, setOf("accounts.feishu.cn", "open.feishu.cn", "accounts.larksuite.com", "open.larksuite.com"))) {
        throw IOException("飞书返回的扫码链接域名异常，已拒绝")
    }
    return FeishuQrSession(
        deviceCode = deviceCode,
        verificationUrl = url,
        intervalSeconds = json.optLong("interval", 5L).coerceIn(1L, 60L),
        expiresInSeconds = json.optLong("expires_in", 600L).coerceIn(60L, 3600L)
    )
}

internal sealed interface FeishuQrPoll {
    data object Pending : FeishuQrPoll
    data object SlowDown : FeishuQrPoll
    /** 扫码账号是 Lark 国际版租户，后续轮询要切到 larksuite 域名。 */
    data object SwitchToLark : FeishuQrPoll
    data class Done(val credential: BotQrCredential) : FeishuQrPoll
    data class Failed(val message: String) : FeishuQrPoll
}

internal fun parseFeishuQrPoll(text: String): FeishuQrPoll {
    val json = runCatching { JSONObject(text) }.getOrNull() ?: return FeishuQrPoll.Pending
    val clientId = json.optString("client_id").trim()
    val clientSecret = json.optString("client_secret").trim()
    val userInfo = json.optJSONObject("user_info")
    if (clientId.isNotBlank() && clientSecret.isNotBlank()) {
        return FeishuQrPoll.Done(
            BotQrCredential(
                id = clientId,
                secret = clientSecret,
                ownerId = userInfo?.optString("open_id")?.trim().orEmpty()
            )
        )
    }
    val tenantBrand = userInfo?.optString("tenant_brand")?.trim()?.lowercase().orEmpty()
    return when (json.optString("error").trim()) {
        "", "authorization_pending" ->
            if (tenantBrand == "lark") FeishuQrPoll.SwitchToLark else FeishuQrPoll.Pending
        "slow_down" -> FeishuQrPoll.SlowDown
        "access_denied" -> FeishuQrPoll.Failed("已在飞书里取消创建")
        "expired_token" -> FeishuQrPoll.Failed("二维码已过期，请重新扫码")
        else -> FeishuQrPoll.Failed("飞书扫码创建失败，请重新扫码或手动填写")
    }
}

suspend fun createFeishuAppWithQrcode(
    client: OkHttpClient,
    isActive: () -> Boolean,
    onQrcode: (String) -> Unit,
    onStatus: (String, String) -> Unit
): BotQrCredential? {
    // init 先确认平台支持 client_secret 方式，不支持就直接报错退回手填。
    val initText = postForm(client, FEISHU_REGISTRATION_URL, mapOf("action" to "init"))
    val methods = runCatching {
        val arr = JSONObject(initText).optJSONArray("supported_auth_methods")
        (0 until (arr?.length() ?: 0)).mapNotNull { arr?.optString(it) }
    }.getOrDefault(emptyList())
    if (methods.isNotEmpty() && "client_secret" !in methods) {
        throw IOException("当前飞书环境不支持扫码创建，请手动填写 AppID / AppSecret")
    }
    val session = parseFeishuQrBegin(
        postForm(
            client,
            FEISHU_REGISTRATION_URL,
            mapOf(
                "action" to "begin",
                "archetype" to "PersonalAgent",
                "auth_method" to "client_secret",
                "request_user_info" to "open_id tenant_brand"
            )
        )
    )
    onQrcode(session.verificationUrl)
    onStatus("waiting", "用手机飞书扫描二维码并确认创建智能体应用。二维码即凭据凭证，请勿截图转发")
    var registrationUrl = FEISHU_REGISTRATION_URL
    var intervalMs = session.intervalSeconds * 1000L
    val ttlMs = minOf(session.expiresInSeconds * 1000L, FEISHU_QR_MAX_TTL_MS)
    val deadline = System.currentTimeMillis() + ttlMs
    while (isActive() && System.currentTimeMillis() < deadline) {
        delay(intervalMs)
        if (!isActive()) return null
        val text = try {
            postForm(
                client,
                registrationUrl,
                mapOf("action" to "poll", "device_code" to session.deviceCode)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            imBoundaryLog("BotQrOnboarding", "飞书扫码轮询失败，继续等待", e)
            continue
        }
        when (val poll = parseFeishuQrPoll(text)) {
            is FeishuQrPoll.Done -> return poll.credential
            is FeishuQrPoll.Failed -> throw IOException(poll.message)
            FeishuQrPoll.SlowDown -> intervalMs = minOf(intervalMs + 5_000L, 60_000L)
            FeishuQrPoll.SwitchToLark -> {
                if (registrationUrl != LARK_REGISTRATION_URL) {
                    registrationUrl = LARK_REGISTRATION_URL
                    onStatus("waiting", "检测到 Lark 账号，正在切换域名继续等待确认")
                }
            }
            FeishuQrPoll.Pending -> Unit
        }
    }
    if (!isActive()) return null
    throw IOException("二维码已过期，请重新扫码")
}

private suspend fun getText(client: OkHttpClient, url: String): String {
    val request = Request.Builder()
        .url(url)
        .header("User-Agent", "hulicode/1.0")
        .get()
        .build()
    return client.newCall(request).await().use { response ->
        val text = response.readBoundedText(BOT_QR_MAX_RESPONSE_BYTES)
        if (!response.isSuccessful) throw IOException("扫码接口请求失败 HTTP ${response.code}")
        text
    }
}

private suspend fun postForm(client: OkHttpClient, url: String, fields: Map<String, String>): String {
    val body = FormBody.Builder().apply {
        fields.forEach { (key, value) -> add(key, value) }
    }.build()
    val request = Request.Builder()
        .url(url)
        .header("User-Agent", "hulicode/1.0")
        .post(body)
        .build()
    return client.newCall(request).await().use { response ->
        val text = response.readBoundedText(BOT_QR_MAX_RESPONSE_BYTES)
        // 设备码流程的 pending/denied 等状态也可能以非 2xx 返回，交给解析层判定；
        // 只有完全没有 JSON 正文时才按 HTTP 错误处理。
        if (text.isBlank() && !response.isSuccessful) {
            throw IOException("扫码接口请求失败 HTTP ${response.code}")
        }
        text
    }
}
