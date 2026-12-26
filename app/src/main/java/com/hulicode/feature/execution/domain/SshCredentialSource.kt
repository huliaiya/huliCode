package com.hulicode.feature.execution.domain

/** 要注入远程服务器的 Git 凭据（store 格式所需字段，每 host 一条）。 */
data class SshGitCredential(
    val host: String,
    val username: String,
    val token: String
)

/** 远程 Git 凭据注入时的凭据来源；由凭据模块实现。 */
interface SshCredentialSource {

    suspend fun gitCredentials(): List<SshGitCredential>

    /** 只返回指定平台 / 主机的凭据（避免把其他平台令牌一并同步到服务器）。 */
    suspend fun gitCredentialsFor(platformId: String?, host: String?): List<SshGitCredential> = gitCredentials()
}
