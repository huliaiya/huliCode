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

    /** 弹窗请用户填写密钥（AI 不接触明文）；用户取消返回 null。 */
    suspend fun requestAdd(
        name: String,
        server: String,
        username: String,
        note: String,
        type: String,
        reason: String,
        sessionId: String = ""
    ): CredentialMeta?

    /**
     * 请求使用凭据：弹窗审批通过后把密钥注入容器环境文件，返回环境变量名与 source 命令；
     * 用户拒绝或凭据不存在返回 null。明文不回传给 AI。
     */
    suspend fun requestUse(idOrName: String, purpose: String, sessionId: String = ""): UseResult?

    data class UseResult(
        val credentialId: String,
        val name: String,
        val envVarName: String,
        val sourceCommand: String
    )

    /** 撤销已注入的环境文件。 */
    suspend fun revokeUse(): Boolean
}
