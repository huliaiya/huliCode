package com.hulicode.feature.imbridge.data

import com.hulicode.feature.imbridge.domain.WhatsAppCloudConfig

import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * WhatsApp Cloud API 出站通道（官方 API，无需公网回调；入站消息必须由 Meta 推送到公网 Webhook，
 * 本端不支持，故仅用于把 AI 回复/通知推送到已 opt-in 的用户）。
 *
 * 24 小时客户服务窗口内可用自由文本；窗口外必须用已审核的模板消息。
 */
class WhatsAppCloudChannel(
    private val config: WhatsAppCloudConfig,
    private val client: OkHttpClient,
    private val onStatus: (String, String?) -> Unit
) {
    fun isConnected(): Boolean = config.phoneNumberId.isNotBlank() && config.accessToken.isNotBlank()

    fun start() {
        imIsolateCallback("WhatsAppCloudChannel", "WhatsApp 状态回调失败") {
            onStatus("connected", null)
        }
    }

    fun stop() {
        imIsolateCallback("WhatsAppCloudChannel", "WhatsApp 状态回调失败") {
            onStatus("stopped", null)
        }
    }

    suspend fun sendText(target: String, text: String) {
        if (text.isBlank()) return
        val phone = target.substringAfterLast(':').ifBlank { target }.trimStart('+')
        val payload = JSONObject()
            .put("messaging_product", "whatsapp")
            .put("recipient_type", "individual")
            .put("to", phone)
        if (config.templateName.isNotBlank()) {
            val components = org.json.JSONArray()
            if (text.isNotBlank()) {
                components.put(JSONObject()
                    .put("type", "body")
                    .put("parameters", org.json.JSONArray().put(JSONObject().put("type", "text").put("text", text.take(1024)))))
            }
            payload.put("type", "template")
                .put("template", JSONObject()
                    .put("name", config.templateName.trim())
                    .put("language", JSONObject().put("code", config.templateLanguage.ifBlank { "en_US" }))
                    .put("components", components))
        } else {
            payload.put("type", "text")
                .put("text", JSONObject().put("body", text.take(4096)))
        }
        post(payload)
    }

    private suspend fun post(payload: JSONObject) {
        val version = config.apiVersion.ifBlank { DEFAULT_API_VERSION }.trim()
        require(version.matches(Regex("v[0-9]+(\\.[0-9]+)?"))) { "WhatsApp API version invalid" }
        require(config.phoneNumberId.all { it.isDigit() }) { "WhatsApp phone number id invalid" }
        val url = "https://graph.facebook.com/$version/${config.phoneNumberId}/messages"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.accessToken}")
            .post(payload.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).await().use { response ->
            val body = response.readBoundedText()
            if (!response.isSuccessful) {
                throw IOException("WhatsApp Cloud API 发送失败 HTTP ${response.code}: ${body.take(200)}")
            }
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (json != null && json.has("error")) {
                throw IOException("WhatsApp Cloud API 错误：${json.optJSONObject("error")?.optString("message") ?: body.take(160)}")
            }
        }
    }

    private companion object {
        const val DEFAULT_API_VERSION = "v23.0"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
