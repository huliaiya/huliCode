package com.hulicode.feature.credentials.data

import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 *   不会把上一个弹窗的批准记到下一个请求头上；resolve 后立即撤下弹窗，
 *   避免批准后弹窗残留期间的误触/系统 dismiss 把结果翻成拒绝；
 * - 请求按队列逐个弹窗（[requestMutex] 串行化）：并发的第二个请求排队等待，
 *   不再被直接拒绝——此前工具层审批已点「允许」、内层却因并发/冷却/用途为空
 *   被静默拒绝，AI 还误报「用户拒绝」，用户感知就是点了允许还是被拒；
 * - 用途/原因未填写时不再直接拒绝：弹窗里明示「未说明具体用途」，
 *   由用户在弹窗里做最终决定（工具层审批已先行，弹窗是最后一道）；
 * - 被拒后不设冷却：每次重试都要先过工具层逐次审批，用户点了允许就应弹窗，
 *   冷却只会把已批准的请求静默打回；
 * - 请求 5 分钟未处理自动超时取消（排队等待不计入），工具调用不会无限挂起；
 * - 结果分型返回（批准/拒绝/取消/超时/参数无效），调用方不得再把
 *   超时、参数问题误报成「用户拒绝」。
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

    /** 添加请求结果：取消与超时、参数无效分开，禁止误报成用户取消。 */
    sealed interface AddOutcome {
        data class Added(val credential: GenericCredential) : AddOutcome
        data object Cancelled : AddOutcome
        data object Timeout : AddOutcome
        data object Invalid : AddOutcome
    }

    /** 使用请求结果：拒绝与超时、参数无效分开，禁止误报成用户拒绝。 */
    enum class UseOutcome { APPROVED, REJECTED, TIMEOUT, INVALID }

    private val _addRequest = MutableStateFlow<AddRequest?>(null)
    val addRequest: StateFlow<AddRequest?> = _addRequest.asStateFlow()

    private val _useRequest = MutableStateFlow<UseRequest?>(null)
    val useRequest: StateFlow<UseRequest?> = _useRequest.asStateFlow()

    private val lock = Any()
    private var addDeferred: CompletableDeferred<GenericCredential?>? = null
    private var useDeferred: CompletableDeferred<Boolean>? = null

    /** 串行化弹窗：并发请求排队逐个弹，不互相拒绝、不叠弹窗。 */
    private val requestMutex = Mutex()

    /** 弹出添加表单等待用户填写；已有待处理请求时排队等待，不直接拒绝。 */
    suspend fun requestAdd(
        name: String,
        server: String,
        username: String,
        type: GenericCredentialType,
        note: String,
        reason: String,
        sessionId: String = ""
    ): AddOutcome {
        if (name.isBlank() || name.length > 128) return AddOutcome.Invalid
        return requestMutex.withLock {
            val deferred = CompletableDeferred<GenericCredential?>()
            val request = AddRequest(
                requestId = UUID.randomUUID().toString(),
                name = name,
                server = server.take(512),
                username = username.take(256),
                type = type,
                note = note.take(1024),
                // 未说明用途也弹窗明示，由用户决定，不静默拒绝已批准的工具调用。
                reason = reason.trim().ifBlank { UNSPECIFIED_REASON }.take(1024),
                sessionId = sessionId
            )
            synchronized(lock) {
                addDeferred = deferred
                _addRequest.value = request
            }
            try {
                val result = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() }
                when {
                    result != null -> AddOutcome.Added(result)
                    deferred.isCompleted -> AddOutcome.Cancelled
                    else -> AddOutcome.Timeout
                }
            } finally {
                synchronized(lock) {
                    if (addDeferred === deferred) {
                        addDeferred = null
                        if (_addRequest.value?.requestId == request.requestId) _addRequest.value = null
                    }
                }
            }
        }
    }

    /**
     * 仅当 [requestId] 与当前在途添加请求一致时才生效，防过期弹窗串话；
     * 生效后立即撤弹窗并原子认领 deferred，重复/并发 resolve 只有
     * 第一次返回 true，后续（含通知按钮与弹窗双击竞态）一律忽略，
     * 不重复批准、不把结果翻转。
     */
    fun resolveAdd(requestId: String, credential: GenericCredential?): Boolean {
        val deferred = synchronized(lock) {
            if (_addRequest.value?.requestId != requestId) return false
            _addRequest.value = null
            addDeferred.also { addDeferred = null }
        }
        return deferred?.complete(credential) ?: false
    }

    /** 弹出使用审批等待用户批准；已有待处理请求时排队等待，不直接拒绝。 */
    suspend fun requestUse(credential: GenericCredential, purpose: String, sessionId: String = ""): UseOutcome {
        return requestMutex.withLock {
            val deferred = CompletableDeferred<Boolean>()
            val request = UseRequest(
                requestId = UUID.randomUUID().toString(),
                credentialId = credential.id,
                name = credential.name,
                server = credential.server,
                username = credential.username,
                maskedSecret = credential.maskedSecret,
                // 未说明用途也弹窗明示，由用户决定，不静默拒绝已批准的工具调用。
                purpose = purpose.trim().ifBlank { UNSPECIFIED_PURPOSE }.take(1024),
                sessionId = sessionId
            )
            synchronized(lock) {
                useDeferred = deferred
                _useRequest.value = request
            }
            try {
                val approved = withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() }
                when {
                    approved == true -> UseOutcome.APPROVED
                    approved == false -> UseOutcome.REJECTED
                    else -> UseOutcome.TIMEOUT
                }
            } finally {
                synchronized(lock) {
                    if (useDeferred === deferred) {
                        useDeferred = null
                        if (_useRequest.value?.requestId == request.requestId) _useRequest.value = null
                    }
                }
            }
        }
    }

    /**
     * 仅当 [requestId] 与当前在途使用请求一致时才生效；生效后立即
     * 撤弹窗并原子认领 deferred，重复/并发 resolve 只有第一次
     * 返回 true，批准后误触拒绝/过期通知不得翻转结果。
     */
    fun resolveUse(requestId: String, approved: Boolean): Boolean {
        val deferred = synchronized(lock) {
            if (_useRequest.value?.requestId != requestId) return false
            _useRequest.value = null
            useDeferred.also { useDeferred = null }
        }
        return deferred?.complete(approved) ?: false
    }

    companion object {
        /** 弹窗等待上限：超时自动取消，避免工具调用与弹窗无限挂起。 */
        const val REQUEST_TIMEOUT_MS = 5 * 60 * 1000L
        const val UNSPECIFIED_PURPOSE = "AI 未说明具体用途，请确认后再批准"
        const val UNSPECIFIED_REASON = "AI 未说明具体用途，请确认后再填写"
    }
}
