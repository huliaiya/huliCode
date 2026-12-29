package com.hulicode.feature.execution.domain

import android.content.Context
import com.hulicode.core.security.KeystoreCipher
import com.hulicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import com.hulicode.core.net.addSensitiveRedirectProtection
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** 沙盒状态诊断：区分闲置暂停、跑满时长、冷却，避免笼统报「已关闭」。 */
data class InstaBoxMachineState(
    val id: String,
    val name: String,
    val state: String,
    val autoSuspendedAt: String? = null,
    val maxRunMinutes: Int? = null,
    val runStartedAt: String? = null,
    val cooldownUntil: String? = null,
    val cooldownReason: String? = null
) {
    /** 沙盒关闭/不可唤醒的原因分类，供日志与界面区分。 */
    val pauseReason: String
        get() {
            // cooldownUntil/autoSuspendedAt 是历史字段：过期冷却、旧的闲置
            // 暂停记录不能把正在运行的沙盒误判成冷却/暂停。先看冷却是否
            // 还没到期，再看当前 state，最后才看历史暂停记录。
            val cooldownMs = cooldownUntil?.trim()?.takeIf { it.isNotEmpty() && it != "null" }?.let { text ->
                runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()
                    ?: runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
            }
            return when {
                cooldownMs != null && cooldownMs > System.currentTimeMillis() -> "max_runtime_cooldown"
                state.equals("running", ignoreCase = true) -> "running"
                !autoSuspendedAt.isNullOrBlank() && autoSuspendedAt != "null" -> "idle_auto_suspended"
                maxRunMinutes == 0 -> "max_run_disabled"
                state.equals("suspended", ignoreCase = true) -> "suspended"
                state.equals("stopped", ignoreCase = true) -> "stopped"
                else -> "running"
            }
        }
}

/** InstaBox API 的可重试冲突：冷却与唤醒竞态都由调用方按等待时间处理，不高频重试。 */
sealed class InstaBoxApiResult<out T> {
    data class Ok<T>(val value: T) : InstaBoxApiResult<T>()
    data class Cooldown(val retryAfterSeconds: Long, val cooldownUntil: String?) : InstaBoxApiResult<Nothing>()
    data class OperationConflict(val retryAfterSeconds: Long = 5L) : InstaBoxApiResult<Nothing>()
    data class Failure(val code: Int, val errorCode: String?, val message: String?) : InstaBoxApiResult<Nothing>()
}

/** 加密保存 InstaBox API Key：只从 Keystore 加密后的 SharedPreferences 读取，绝不进日志。 */
@Singleton
class InstaBoxCredentialStore @Inject constructor(@ApplicationContext private val context: Context) {
    private val prefs = context.getSharedPreferences("instabox_credentials", Context.MODE_PRIVATE)

    fun saveApiKey(apiKey: String) {
        prefs.edit().putString(KEY_API_KEY, KeystoreCipher.encryptString(apiKey.trim())).apply()
    }

    fun readApiKey(): String? = prefs.getString(KEY_API_KEY, null)
        ?.takeIf { it.isNotBlank() }
        ?.let { KeystoreCipher.decryptString(it).takeIf { value -> value.isNotBlank() } }

    fun saveMachineId(machineId: String) {
        prefs.edit().putString(KEY_MACHINE_ID, machineId.trim()).apply()
    }

    fun readMachineId(): String? = prefs.getString(KEY_MACHINE_ID, null)?.takeIf { it.isNotBlank() }

    fun clear() = prefs.edit().clear().apply()

    private companion object {
        const val KEY_API_KEY = "api_key"
        const val KEY_MACHINE_ID = "machine_id"
    }
}

/**
 * InstaBox 官方 API 的最小客户端（只读状态 + 活动租约 + 唤醒）。
 *
 * 依据 https://instabox.sh/docs/machines/auto-pause ：
 * - 活动租约 PUT /v1/machines/{id}/activity-leases/{taskID}，ttlSeconds 30..3600；DELETE 释放。
 * - 租约只防闲置暂停，不算真实使用；延长时长靠 exec/文件/端口/SSH 流量，故需双通道。
 * - 冷却 409 machine_cooldown 带 retryAfterSeconds / cooldownUntil，禁止高频重试。
 * - 唤醒最长等 45 秒，仍在运行的放回 409 operation_conflict。
 */
@Singleton
class InstaBoxApiClient @Inject constructor(
    private val credentials: InstaBoxCredentialStore
) {
    private val http = OkHttpClient.Builder()
        .addSensitiveRedirectProtection()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(50, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun listMachines(): InstaBoxApiResult<List<InstaBoxMachineState>> = request(
        method = "GET",
        path = "/v1/machines",
        body = null,
        parse = { json ->
            val array = json.optJSONArray("machines") ?: org.json.JSONArray()
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let { it.toMachineState() }
            }
        }
    )

    suspend fun getMachine(machineId: String): InstaBoxApiResult<InstaBoxMachineState> = request(
        method = "GET",
        path = "/v1/machines/$machineId",
        body = null,
        parse = { it.toMachineState() }
    )

    /** 续租或建立活动租约；ttlSeconds 取 3600，每 20 分钟续租一次。 */
    suspend fun renewLease(machineId: String, taskId: String, ttlSeconds: Int = 3600): InstaBoxApiResult<Unit> =
        request(
            method = "PUT",
            path = "/v1/machines/$machineId/activity-leases/$taskId",
            body = JSONObject().put("ttlSeconds", ttlSeconds).toString(),
            parse = { Unit }
        )

    suspend fun releaseLease(machineId: String, taskId: String): InstaBoxApiResult<Unit> = request(
        method = "DELETE",
        path = "/v1/machines/$machineId/activity-leases/$taskId",
        body = null,
        parse = { Unit }
    )

    suspend fun wake(machineId: String): InstaBoxApiResult<Unit> = request(
        method = "POST",
        path = "/v1/machines/$machineId/wake",
        body = "{}",
        parse = { Unit }
    )

    private suspend fun <T> request(
        method: String,
        path: String,
        body: String?,
        parse: (JSONObject) -> T
    ): InstaBoxApiResult<T> = withContext(Dispatchers.IO) {
        val apiKey = credentials.readApiKey()
            ?: return@withContext InstaBoxApiResult.Failure(401, "missing_api_key", "未配置 InstaBox API Key")
        val builder = Request.Builder()
            .url(BASE_URL + path)
            .header("X-API-Key", apiKey)
            .method(method, body?.toRequestBody(JSON_MEDIA))
        val call = try {
            http.newCall(builder.build())
        } catch (e: Exception) {
            return@withContext InstaBoxApiResult.Failure(0, "invalid_request", e.message)
        }
        try {
            call.execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrNull()
                if (response.isSuccessful) {
                    val parsed = runCatching { parse(json ?: JSONObject()) }
                    return@use if (parsed.isSuccess) {
                        InstaBoxApiResult.Ok(parsed.getOrThrow())
                    } else {
                        InstaBoxApiResult.Failure(response.code, "invalid_response", parsed.exceptionOrNull()?.message)
                    }
                }
                // 错误码可能在顶层 code，也可能嵌套在 error.code：两处都认，
                // 否则 machine_cooldown 识别不到、冷却截止永远登记不上。
                val errorObj = json?.optJSONObject("error")
                val errorCode = json?.optString("code").takeUnless { it.isNullOrBlank() }
                    ?: errorObj?.optString("code").takeUnless { it.isNullOrBlank() }
                val error = when (errorCode) {
                    "machine_cooldown" -> {
                        val seconds = json?.optLong("retryAfterSeconds")?.takeIf { it > 0 }
                            ?: errorObj?.optLong("retryAfterSeconds")?.takeIf { it > 0 }
                            ?: response.header("Retry-After")?.toLongOrNull()?.takeIf { it > 0 }
                            ?: 60L
                        return@use InstaBoxApiResult.Cooldown(
                            seconds,
                            json?.optString("cooldownUntil")?.takeIf { it.isNotBlank() }
                                ?: errorObj?.optString("cooldownUntil")
                        )
                    }
                    "operation_conflict" -> {
                        val seconds = json?.optLong("retryAfterSeconds")?.takeIf { it > 0 } ?: 5L
                        return@use InstaBoxApiResult.OperationConflict(seconds)
                    }
                    else -> InstaBoxApiResult.Failure(
                        response.code,
                        errorCode,
                        json?.optString("message")?.takeIf { it.isNotBlank() } ?: "HTTP ${response.code}"
                    )
                }
                error
            }
        } catch (e: Exception) {
            // 不记录响应体或请求头，防止 API Key / 敏感内容进日志。
            FileLogger.d(TAG, "InstaBox API 请求失败: method=$method path=$path ${e.javaClass.simpleName}")
            InstaBoxApiResult.Failure(0, "network_error", e.message)
        }
    }

    private fun JSONObject.toMachineState(): InstaBoxMachineState = InstaBoxMachineState(
        id = optString("id"),
        name = optString("name"),
        state = optString("state"),
        autoSuspendedAt = nullableString("autoSuspendedAt"),
        maxRunMinutes = optInt("maxRunMinutes", -1).takeIf { it >= 0 },
        runStartedAt = nullableString("runStartedAt"),
        cooldownUntil = nullableString("cooldownUntil"),
        cooldownReason = nullableString("cooldownReason")
    )

    private fun JSONObject.nullableString(key: String): String? =
        takeIf { !it.isNull(key) }?.optString(key)?.takeIf { it.isNotBlank() }

    private companion object {
        const val TAG = "InstaBoxApiClient"
        const val BASE_URL = "https://api.instabox.sh"
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
