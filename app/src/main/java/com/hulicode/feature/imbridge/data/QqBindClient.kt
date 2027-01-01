package com.hulicode.feature.imbridge.data

import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class QqBindTask(val taskId: String, val bindKey: String, val url: String)

data class QqBindCredential(val appId: String, val appSecret: String, val userOpenId: String?)

/** QQ 官方机器人扫码绑定：create_bind_task -> 轮询 poll_bind_result -> AES-256-GCM 解密 AppSecret。 */
class QqBindClient(private val client: OkHttpClient) {
    private val random = SecureRandom()

    suspend fun createBindTask(): QqBindTask {
        val keyBytes = ByteArray(32).also(random::nextBytes)
        val bindKey = Base64.getEncoder().encodeToString(keyBytes)
        val resp = postJson("/lite/create_bind_task", JSONObject().put("key", bindKey))
        if (resp.optInt("retcode", -1) != 0) {
            throw IllegalStateException(resp.optString("msg").ifBlank { "create_bind_task 失败" })
        }
        val taskId = resp.optJSONObject("data")?.optString("task_id").orEmpty()
        if (taskId.isBlank()) throw IllegalStateException("create_bind_task 没有返回 task_id")
        val url = "$BIND_HOST/qqbot/openclaw/connect.html?task_id=${URLEncoder.encode(taskId, "UTF-8")}&source=&_wv=2"
        return QqBindTask(taskId, bindKey, url)
    }

    suspend fun waitForBind(
        task: QqBindTask,
        isActive: () -> Boolean,
        onStatus: (String, String) -> Unit
    ): QqBindCredential? {
        onStatus("waiting", "用手机 QQ 扫描二维码")
        val deadline = System.currentTimeMillis() + 5 * 60_000L
        while (isActive() && System.currentTimeMillis() < deadline) {
            val resp = runCatching {
                postJson("/lite/poll_bind_result", JSONObject().put("task_id", task.taskId))
            }.imRethrowCancellation("QqBindClient", "QQ 扫码绑定轮询失败，继续等待")
                .getOrNull()
            if (resp == null) {
                delay(2_000)
                continue
            }
            if (resp.optInt("retcode", -1) != 0) {
                throw IllegalStateException(resp.optString("msg").ifBlank { "poll_bind_result 失败" })
            }
            val data = resp.optJSONObject("data") ?: JSONObject()
            when (data.optInt("status", 0)) {
                2 -> {
                    val appId = data.optString("bot_appid")
                    val encrypted = data.optString("bot_encrypt_secret")
                    if (appId.isBlank() || appId == "0" || encrypted.isBlank()) {
                        onStatus("error", "服务端说绑定完成，但没有下发 AppID 或 AppSecret")
                        return null
                    }
                    val secret = decryptBindSecret(encrypted, task.bindKey)
                    onStatus("confirmed", "绑定成功")
                    return QqBindCredential(
                        appId = appId,
                        appSecret = secret,
                        userOpenId = data.optString("user_openid").takeIf { it.isNotBlank() }
                    )
                }
                3 -> {
                    onStatus("expired", "二维码已过期，请重新生成")
                    return null
                }
            }
            delay(2_000)
        }
        if (isActive()) onStatus("expired", "二维码已过期，请重新生成")
        return null
    }

    private suspend fun postJson(path: String, body: JSONObject): JSONObject {
        val response = client.newCall(
            Request.Builder()
                .url(BIND_HOST + path)
                .post(body.toString().toRequestBody(JSON))
                .build()
        ).await()
        response.use {
            val text = it.readBoundedText()
            if (!it.isSuccessful) throw IllegalStateException("$path HTTP ${it.code}: ${text.take(200)}")
            return runCatching { JSONObject(text) }.getOrNull()
                ?: throw IllegalStateException("$path 返回的不是 JSON")
        }
    }

    private fun decryptBindSecret(encryptedBase64: String, bindKeyBase64: String): String {
        val key = Base64.getDecoder().decode(bindKeyBase64)
        require(key.size == 32) { "绑定密钥长度不是 32 字节" }
        val body = Base64.getDecoder().decode(encryptedBase64)
        require(body.size >= 12 + 16 + 1) { "加密的 AppSecret 结构不完整" }
        val iv = body.copyOfRange(0, 12)
        val cipherText = body.copyOfRange(12, body.size - 16)
        val authTag = body.copyOfRange(body.size - 16, body.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val combined = cipherText + authTag
        return String(cipher.doFinal(combined), Charsets.UTF_8)
    }

    private companion object {
        const val BIND_HOST = "https://q.qq.com"
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
