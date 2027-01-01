package com.hulicode.feature.settings.data.remote

import android.content.Context
import com.hulicode.R
import com.hulicode.core.net.AppProxy
import com.hulicode.core.net.addSensitiveRedirectProtection
import com.hulicode.core.util.FileLogger
import com.hulicode.core.util.runCatchingNonFatal
import com.hulicode.feature.agent.domain.notification.AgentPushNotifier
import com.hulicode.feature.settings.data.repository.PushNotificationConfig
import com.hulicode.feature.settings.data.repository.PushNotificationSettingsRepository
import com.hulicode.feature.settings.data.repository.PushWebhookType
import com.hulicode.feature.settings.domain.model.PushNotificationSender
import com.hulicode.feature.settings.domain.model.PushSendResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

@Singleton
class PushNotificationDispatcher @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: PushNotificationSettingsRepository
) : AgentPushNotifier, PushNotificationSender {

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .proxyAuthenticator(AppProxy.okHttpAuthenticator)
            .addSensitiveRedirectProtection()
            .build()
    }

    override suspend fun notifyAgentCompleted(sessionTitle: String, request: String) {
        val config = runCatching { repository.snapshot() }.getOrNull() ?: return
        sendEvent(
            config = config,
            eventEnabled = config.notifyOnComplete,
            title = context.getString(R.string.push_msg_completed_title),
            content = context.getString(
                R.string.push_msg_completed_body,
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(sessionTitle).ifBlank { context.getString(R.string.chat_default_session_title) },
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(request.take(800))
            )
        )
    }

    override suspend fun notifyAgentFailed(sessionTitle: String, request: String, error: String) {
        val config = runCatching { repository.snapshot() }.getOrNull() ?: return
        sendEvent(
            config = config,
            eventEnabled = config.notifyOnFailure,
            title = context.getString(R.string.push_msg_failed_title),
            content = context.getString(
                R.string.push_msg_failed_body,
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(sessionTitle).ifBlank { context.getString(R.string.chat_default_session_title) },
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(request.take(600)),
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(error.take(600))
            )
        )
    }

    override suspend fun notifyApprovalRequired(sessionTitle: String, label: String) {
        val config = runCatching { repository.snapshot() }.getOrNull() ?: return
        sendEvent(
            config = config,
            eventEnabled = config.notifyOnApproval,
            title = context.getString(R.string.push_msg_approval_title),
            content = context.getString(
                R.string.push_msg_approval_body,
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(sessionTitle).ifBlank { context.getString(R.string.chat_default_session_title) },
                com.hulicode.core.util.LogRedactor.redactInlineSecrets(label)
            )
        )
    }

    override suspend fun sendTest(): PushSendResult {
        val config = runCatching { repository.snapshot() }.getOrElse {
            return PushSendResult(false, it.message ?: "读取推送配置失败")
        }
        return sendChannels(
            config = config,
            title = context.getString(R.string.push_msg_test_title),
            content = context.getString(R.string.push_msg_test_body)
        )
    }

    private suspend fun sendEvent(
        config: PushNotificationConfig,
        eventEnabled: Boolean,
        title: String,
        content: String
    ) {
        if (!config.enabled || !eventEnabled) return
        val result = sendChannels(config, title, content)
        if (!result.ok) FileLogger.w(TAG, "外部消息推送失败：${result.message}")
    }

    private suspend fun sendChannels(
        config: PushNotificationConfig,
        title: String,
        content: String
    ): PushSendResult {
        if (!config.webhookEnabled && !config.emailEnabled) {
            return PushSendResult(false, context.getString(R.string.push_msg_no_channel))
        }
        val errors = mutableListOf<String>()
        var sent = 0
        if (config.webhookEnabled) {
            runCatching { sendWebhook(config, title, content) }
                .onSuccess { sent++ }
                .onFailure { errors += "Webhook: ${it.message ?: it.javaClass.simpleName}" }
        }
        if (config.emailEnabled) {
            val emailConfig = SmtpMailConfig(
                host = config.smtpHost,
                port = config.smtpPort,
                username = config.smtpUsername,
                password = config.smtpPassword,
                from = config.smtpFrom,
                to = config.smtpTo,
                security = config.smtpSecurity.name
            )
            runCatchingNonFatal {
                withContext(Dispatchers.IO) {
                    SmtpMailClient.send(emailConfig, title, content)
                }
            }.onSuccess { sent++ }
                .onFailure { errors += "Email: ${it.message ?: it.javaClass.simpleName}" }
        }
        return if (errors.isEmpty() && sent > 0) {
            PushSendResult(true, context.getString(R.string.push_msg_sent, sent))
        } else {
            val message = if (sent > 0) {
                context.getString(R.string.push_msg_partial, sent, errors.joinToString("；"))
            } else {
                errors.joinToString("；").ifBlank { context.getString(R.string.push_msg_failed) }
            }
            PushSendResult(false, message)
        }
    }

    private suspend fun sendWebhook(config: PushNotificationConfig, title: String, content: String) {
        val url = config.webhookUrl.trim()
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val host = uri?.host?.lowercase().orEmpty()
        val privateHost = host == "localhost" || host.startsWith("127.") || host.startsWith("192.168.") ||
            host.startsWith("10.") || host.endsWith(".local")
        if (uri == null || host.isBlank() || uri.userInfo != null ||
            (uri.scheme != "https" && !(uri.scheme == "http" && privateHost))) {
            throw IOException("Webhook 公网地址必须使用 https")
        }
        val text = "$title\n$content"
        val payload = when (config.webhookType) {
            PushWebhookType.WECOM, PushWebhookType.DINGTALK -> JSONObject()
                .put("msgtype", "text")
                .put("text", JSONObject().put("content", text))
            PushWebhookType.FEISHU -> JSONObject()
                .put("msg_type", "text")
                .put("content", JSONObject().put("text", text))
            PushWebhookType.GENERIC -> JSONObject()
                .put("title", title)
                .put("content", content)
                .put("text", text)
                .put("timestamp", System.currentTimeMillis())
        }
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw IOException("HTTP ${response.code} ${body.take(160)}")
                if (config.webhookType != PushWebhookType.GENERIC && body.isNotBlank()) {
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    val errCode = json?.optInt("errcode", 0)?.takeIf { it != 0 }
                        ?: json?.optInt("code", 0)?.takeIf { it != 0 }
                    if (errCode != null) {
                        throw IOException("平台返回错误码 $errCode：${json?.optString("errmsg").orEmpty().ifBlank { body.take(160) }}")
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "PushNotification"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
