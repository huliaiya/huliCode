package com.hulicode.feature.credentials.data

import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 请求添加/使用通用凭据的弹窗桥：工具调用挂起等待，用户在全局弹窗里填密钥或批准使用。
 * AI 只拿到凭据 id/名称/环境变量名，永不接触用户在弹窗里填的明文。
 *
 * 竞态与超时约束：
 * - 每个请求带唯一 requestId，resolve 必须带回同一 requestId，过期/串话的回调直接忽略，
 *   不会把上一个弹窗的批准记到下一个请求头上；
 * - 同类请求同时只允许一个在途（原子占位），并发第二个直接拒绝；
 * - 请求 5 分钟未处理自动超时取消，工具调用不会无限挂起，弹窗随之关闭；
 * - 「先问后弹」代码约束：添加必须带 reason（用途说明）、使用必须带 purpose，
 *   为空直接拒绝不弹窗——AI 必须先向用户问清用途并说明，不能一上来就弹凭证窗。
 */
@Singleton
class GenericCredentialRequestManager @Inject constructor() {

    data class AddRequest(
        val requestId: String,
        val name: String,
        val server: String,
        val username: String,
        val type: GenericCredentialType,
        val note: String,
        val reason: String,
        /** 发起会话 id：后台通知标注归属、点击直达该会话。 */
        val sessionId: String = ""
    )

    data class UseRequest(
        val requestId: String,
        val credentialId: String,
        val name: String,
        val server: String,
        val username: String,
        val maskedSecret: String,
        val purpose: String,
        val sessionId: String = ""
    )

    private val _addRequest = MutableStateFlow<AddRequest?>(null)
    val addRequest: StateFlow<AddRequest?> = _addRequest.asStateFlow()

    private val _useRequest = MutableStateFlow<UseRequest?>(null)
    val useRequest: StateFlow<UseRequest?> = _useRequest.asStateFlow()

    private val lock = Any()
    private var addDeferred: CompletableDeferred<GenericCredential?>? = null
    private var useDeferred: CompletableDeferred<Boolean>? = null
    /** 上次请求被拒/超时时刻：冷却期内不再弹窗，防 AI 循环刷弹窗 DoS。 */
    private var lastRejectedAtMs = 0L

    /** 弹出添加表单等待用户填写；已有待处理请求或未说明用途时直接返回 null（不叠弹窗）。 */
    suspend fun requestAdd(
        name: String,
        server: String,
        username: String,
        type: GenericCredentialType,
        note: String,
        reason: String,
        sessionId: String = ""
    ): GenericCredential? {
        if (name.isBlank() || reason.isBlank()) return null
        if (name.length > 128 || server.length > 512 || username.length > 256 ||
            note.length > 1024 || reason.length > 1024
        ) return null
        val deferred = CompletableDeferred<GenericCredential?>()
        val request = AddRequest(
            requestId = UUID.randomUUID().toString(),
            name = name, server = server, username = username,
            type = type, note = note, reason = reason, sessionId = sessionId
        )
        synchronized(lock) {
            if (_addRequest.value != null || _useRequest.value != null) return null
            if (System.currentTimeMillis() - lastRejectedAtMs < REJECT_COOLDOWN_MS) return null
            addDeferred = deferred
            _addRequest.value = request
        }
        return try {
            val result = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() }
            if (result == null) synchronized(lock) { lastRejectedAtMs = System.currentTimeMillis() }
            result
        } finally {
            synchronized(lock) {
                if (addDeferred === deferred) {
                    addDeferred = null
                    if (_addRequest.value?.requestId == request.requestId) _addRequest.value = null
                }
            }
        }
    }

    /** 仅当 [requestId] 与当前在途添加请求一致时才生效，防过期弹窗串话。 */
    fun resolveAdd(requestId: String, credential: GenericCredential?) {
        val deferred = synchronized(lock) {
            if (_addRequest.value?.requestId != requestId) return
            addDeferred
        }
        deferred?.complete(credential)
    }

    /** 弹出使用审批等待用户批准；已有待处理请求或未说明用途时直接拒绝。 */
    suspend fun requestUse(credential: GenericCredential, purpose: String, sessionId: String = ""): Boolean {
        if (purpose.isBlank() || purpose.length > 1024) return false
        val deferred = CompletableDeferred<Boolean>()
        val request = UseRequest(
            requestId = UUID.randomUUID().toString(),
            credentialId = credential.id,
            name = credential.name,
            server = credential.server,
            username = credential.username,
            maskedSecret = credential.maskedSecret,
            purpose = purpose,
            sessionId = sessionId
        )
        synchronized(lock) {
            if (_useRequest.value != null || _addRequest.value != null) return false
            if (System.currentTimeMillis() - lastRejectedAtMs < REJECT_COOLDOWN_MS) return false
            useDeferred = deferred
            _useRequest.value = request
        }
        return try {
            val approved = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() } ?: false
            if (!approved) synchronized(lock) { lastRejectedAtMs = System.currentTimeMillis() }
            approved
        } finally {
            synchronized(lock) {
                if (useDeferred === deferred) {
                    useDeferred = null
                    if (_useRequest.value?.requestId == request.requestId) _useRequest.value = null
                }
            }
        }
    }

    /** 仅当 [requestId] 与当前在途使用请求一致时才生效。 */
    fun resolveUse(requestId: String, approved: Boolean) {
        val deferred = synchronized(lock) {
            if (_useRequest.value?.requestId != requestId) return
            useDeferred
        }
        deferred?.complete(approved)
    }

    companion object {
        /** 弹窗等待上限：超时自动取消，避免工具调用与弹窗无限挂起。 */
        const val REQUEST_TIMEOUT_MS = 5 * 60 * 1000L
        /** 被拒/超时后冷却：期间新请求直接拒绝不弹窗。 */
        const val REJECT_COOLDOWN_MS = 30 * 1000L
    }
}
