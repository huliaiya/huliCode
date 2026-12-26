package com.hulicode.feature.credentials.domain.repository

import com.hulicode.feature.credentials.domain.model.GitCredential
import kotlinx.coroutines.flow.Flow

/**
 * Git 凭据仓储。凭据按平台 + 主机匹配注入：push/pull 前解析当前 remote 的 host / platform，
 * 从同平台账号中选取对应凭证，不会串用其他平台的令牌。
 */
interface CredentialRepository {
    fun getAll(): Flow<List<GitCredential>>

    /** 优先默认凭据，无默认回退该 host 任意一条。供注入链路调用。 */
    suspend fun findForHost(host: String): GitCredential?

    /** 按远程地址匹配同主机、同平台的凭证（可能多个账号，由调用方选择或取默认）。 */
    suspend fun findForRemote(url: String): List<GitCredential>

    suspend fun findById(id: String): GitCredential?

    suspend fun save(credential: GitCredential)

    suspend fun delete(id: String)

    /** 记录最近一次连接测试结果。 */
    suspend fun markVerified(id: String, ok: Boolean, message: String?)

    /** 把指定凭据设为该主机的默认账号（调整 git-credentials 文件里的顺序）。 */
    suspend fun setDefault(id: String)
}
