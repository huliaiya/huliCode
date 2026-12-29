package com.hulicode.feature.execution.domain

/** 要注入远程服务器的 Git 凭据（store 格式所需字段，每 host 一条）。 */
data class SshGitCredential(
    val host: String,
    val username: String,
    val token: String
)

/**
 * 远程 Git 凭据注入时的凭据来源；由凭据模块实现。
 *
 * 默认自动注入：连接/命令前由 [RemoteSshConnection.ensureGitCredentialsInjected]
 * 查询 [shouldAutoInject]，用户未在凭证页按服务器关掉即注入全部已保存的
 * Git 凭证（每 host 一条），AI shell / 终端 / Git 操作无需手动开开关。
 */
interface SshCredentialSource {

    /** 全部要注入的凭据（每 host 一条）；无凭据时空列表。 */
    suspend fun gitCredentials(): List<SshGitCredential>

    /** 该服务器是否自动注入（默认开，用户显式关掉才为 false）。 */
    suspend fun shouldAutoInject(host: String, port: Int, username: String): Boolean = true

    /** 只返回指定平台 / 主机的凭据（避免把其他平台令牌一并同步到服务器）。 */
    suspend fun gitCredentialsFor(platformId: String?, host: String?): List<SshGitCredential> = gitCredentials()
}
