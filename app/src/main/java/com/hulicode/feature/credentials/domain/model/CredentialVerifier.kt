package com.hulicode.feature.credentials.domain.model

/** 凭据连接测试失败原因分类。 */
enum class CredentialVerifyError { INVALID_TOKEN, FORBIDDEN, NETWORK, UNKNOWN }

/** 连接测试结果：ok=false 时 error 区分令牌错误、权限不足、网络不通或未知。 */
data class CredentialVerifyResult(
    val ok: Boolean,
    val message: String? = null,
    val username: String? = null,
    val error: CredentialVerifyError? = null
)

/** 凭据连接测试端口：验证令牌是否有效、权限是否足够、网络是否可达。 */
interface CredentialVerifier {
    suspend fun verify(credential: GitCredential): CredentialVerifyResult
}
