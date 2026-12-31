package com.hulicode.feature.agent.domain.tool.credential

/**
 * AI 凭据工具端口：由 credentials feature 实现并 Hilt 绑定，agent 不直接依赖凭据存储。
 * 所有返回值都不含明文密钥——AI 只拿到 id/名称/掩码/环境变量引用。
 */
interface CredentialToolPort {

    data class CredentialMeta(
        val id: String,
        val name: String,
        val server: String,
        val username: String,
        val type: String,
        val maskedSecret: String,
        val note: String
    )

    /** 请求未成功的真实原因：禁止把超时/不存在/参数问题误报成「用户拒绝」。 */
    enum class Failure { USER_CANCELLED, USER_REJECTED, TIMEOUT, NOT_FOUND, INVALID_REQUEST, CREDENTIAL_CHANGED }

    sealed interface RequestAddResult {
        data class Added(val meta: CredentialMeta) : RequestAddResult
        data class Failed(val failure: Failure) : RequestAddResult
    }

    sealed interface RequestUseResult {
        data class Approved(val result: UseResult) : RequestUseResult
        data class Failed(val failure: Failure) : RequestUseResult
    }

    suspend fun list(): List<CredentialMeta>

    /** AI 已从用户处拿到明文时直接添加（工具层已走用户审批）。返回新凭据元数据。 */
    suspend fun add(
        name: String,
        server: String,
        username: String,
        secret: String,
        note: String,
        type: String
    ): CredentialMeta

    /** 弹窗请用户填写密钥（AI 不接触明文）；取消/超时/参数无效分型返回。 */
    suspend fun requestAdd(
        name: String,
        server: String,
        username: String,
        note: String,
        type: String,
        reason: String,
        sessionId: String = ""
    ): RequestAddResult

    /**
     * 请求使用凭据：弹窗审批通过后把密钥注入容器环境文件，返回环境变量名与 source 命令；
     * 拒绝/超时/凭据不存在分型返回。明文不回传给 AI。
     */
    suspend fun requestUse(idOrName: String, purpose: String, sessionId: String = ""): RequestUseResult

    data class UseResult(
        val credentialId: String,
        val name: String,
        val envVarName: String,
        val sourceCommand: String
    )

    /**
     * 撤销已注入的环境文件。[sessionId] 非空时只撤销该会话作用域的
     * 注入，不影响其他会话已批准的注入；为空时撤销全部。
     */
    suspend fun revokeUse(sessionId: String = ""): Boolean
}
