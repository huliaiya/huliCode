package com.hulicode.feature.credentials.data

import com.hulicode.feature.credentials.domain.model.GenericCredential
import com.hulicode.feature.credentials.domain.model.GenericCredentialType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * AI 请求添加/使用通用凭据的弹窗桥：工具调用挂起等待，用户在全局弹窗里填密钥或批准使用。
 * AI 只拿到凭据 id/名称/环境变量名，永不接触用户在弹窗里填的明文。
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
        val reason: String
    )

    data class UseRequest(
        val requestId: String,
        val credentialId: String,
        val name: String,
        val server: String,
        val username: String,
        val maskedSecret: String,
        val purpose: String
    )

    private val _addRequest = MutableStateFlow<AddRequest?>(null)
    val addRequest: StateFlow<AddRequest?> = _addRequest.asStateFlow()

    private val _useRequest = MutableStateFlow<UseRequest?>(null)
    val useRequest: StateFlow<UseRequest?> = _useRequest.asStateFlow()

    private var addDeferred: CompletableDeferred<GenericCredential?>? = null
    private var useDeferred: CompletableDeferred<Boolean>? = null

    /** 弹出添加表单等待用户填写；已有待处理请求时直接返回 null（不叠弹窗）。 */
    suspend fun requestAdd(
        name: String,
        server: String,
        username: String,
        type: GenericCredentialType,
        note: String,
        reason: String
    ): GenericCredential? {
        if (_addRequest.value != null) return null
        val deferred = CompletableDeferred<GenericCredential?>()
        addDeferred = deferred
        _addRequest.value = AddRequest(
            requestId = UUID.randomUUID().toString(),
            name = name, server = server, username = username,
            type = type, note = note, reason = reason
        )
        return try {
            deferred.await()
        } finally {
            if (addDeferred === deferred) {
                addDeferred = null
                _addRequest.value = null
            }
        }
    }

    fun resolveAdd(credential: GenericCredential?) {
        addDeferred?.complete(credential)
    }

    /** 弹出使用审批等待用户批准；已有待处理请求时直接拒绝。 */
    suspend fun requestUse(credential: GenericCredential, purpose: String): Boolean {
        if (_useRequest.value != null) return false
        val deferred = CompletableDeferred<Boolean>()
        useDeferred = deferred
        _useRequest.value = UseRequest(
            requestId = UUID.randomUUID().toString(),
            credentialId = credential.id,
            name = credential.name,
            server = credential.server,
            username = credential.username,
            maskedSecret = credential.maskedSecret,
            purpose = purpose
        )
        return try {
            deferred.await()
        } finally {
            if (useDeferred === deferred) {
                useDeferred = null
                _useRequest.value = null
            }
        }
    }

    fun resolveUse(approved: Boolean) {
        useDeferred?.complete(approved)
    }
}
