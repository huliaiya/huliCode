package com.hulicode.feature.credentials.data

import android.content.Context
import com.hulicode.core.util.FileLogger
import com.hulicode.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.hulicode.feature.credentials.data.remote.GitOAuthClient
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * OAuth access token 自动刷新（GitHub / GitLab / Gitee 统一入口）。
 *
 * Git 操作前（credential helper 索取、远程注入、GitHub API 取 token、凭据页复验）
 * 都先经这里：token 已过期（或 60 秒内过期）且有 refresh token 时刷新并回写仓储，
 * 避免 git 操作直接拿过期 token 失败。刷新失败时返回原凭据（由上层走弹窗/报错），不抛错。
 * 同一凭据并发刷新串行化，避免 refresh token 轮换时互相覆盖。
 * 轮换后旧 refresh token 立即失效：新令牌先写 [OAuthRotationJournal]
 * 再回写仓储并重试，回写失败/进程被杀后下次先恢复 journal，
 * 绝不丢弃已轮换的新令牌、也不拿失效的旧 refresh token 再刷新。
 */
@Singleton
class OAuthTokenRefresher @Inject constructor(
    @param:ApplicationContext context: Context,
    private val repository: CredentialRepository,
    private val gitOAuthClient: GitOAuthClient,
    private val gitHubClient: GitHubDeviceFlowClient,
    private val oauthAppConfigStore: OAuthAppConfigStore
) {
    private companion object {
        const val TAG = "OAuthTokenRefresher"
        const val EXPIRY_SKEW_MS = 60_000L
    }

    private val locks = ConcurrentHashMap<String, Mutex>()

    private val journal = OAuthRotationJournal(context)

    /** journal 也写失败时的内存兜底：本进程内不丢已轮换令牌。 */
    private val pendingRotations = ConcurrentHashMap<String, OAuthRotationJournal.Entry>()

    /** token 未过期或无 refresh 信息时原样返回；过期则刷新、保存并返回新凭据。 */
    suspend fun refreshIfExpired(credential: GitCredential): GitCredential {
        // 平台与 host 不匹配（如备份塞入的 gitlab 平台 + 第三方 host）绝不刷新，
        // 否则官方新 token 会被回填给第三方 host。自建 GitLab 实例凭本机
        // OAuth 应用配置作信任锚放行，端点走该实例自己的 /oauth/token。
        if (refreshEndpointFor(credential) == null) return credential
        val lock = locks.getOrPut(credential.id) { Mutex() }
        return lock.withLock {
            // 锁内重读：并发调用可能已刷新过。凭据已被删除时清理 journal
            // 并原样返回，绝不靠 journal/刷新把已删凭据复活落盘。
            val latest = repository.findById(credential.id)
            if (latest == null) {
                journal.clear(credential.id)
                pendingRotations.remove(credential.id)
                return@withLock credential
            }
            // 先恢复未落盘的轮换：journal/内存里有新令牌时，仓储里的旧
            // refresh token 已被服务端作废，必须先把新令牌落盘再谈刷新。
            recoverPendingRotation(latest)?.let { return@withLock it }
            val endpoint = refreshEndpointFor(latest) ?: return@withLock latest
            if (!isExpired(latest)) return@withLock latest
            runCatching {
                val tokens = when (latest.platformId) {
                    "github" -> gitHubClient.refreshAccessToken(latest.oauthRefreshToken)
                    else -> {
                        val appConfig = oauthAppConfigStore.load(latest.platformId)
                        // secret/代换只属于登记的那个 client_id：凭据 client 与
                        // 本机配置不一致时绝不把 secret 发给错配的应用。
                        val clientMatches = appConfig.clientId == latest.oauthClientId
                        gitOAuthClient.refresh(
                            platformId = latest.platformId,
                            clientId = latest.oauthClientId,
                            clientSecret = if (clientMatches) appConfig.clientSecret else "",
                            refreshToken = latest.oauthRefreshToken,
                            endpoint = endpoint,
                            proxyUrl = if (clientMatches) appConfig.proxyUrl else ""
                        )
                    }
                }
                val updated = latest.copy(
                    token = tokens.accessToken,
                    oauthRefreshToken = tokens.refreshToken.ifBlank { latest.oauthRefreshToken },
                    oauthExpiresAt = GitOAuth.expiresAt(System.currentTimeMillis(), tokens.expiresInSeconds)
                )
                // 服务端可能已轮换 refresh token：先写 journal 再回写仓储，
                // 回写失败重试；仍失败保留 journal+内存，下次先恢复，
                // 本次直接返回新令牌可用，绝不把新令牌丢弃退回旧凭据。
                val entry = OAuthRotationJournal.Entry(
                    host = updated.host,
                    username = updated.username,
                    accessToken = updated.token,
                    refreshToken = updated.oauthRefreshToken,
                    expiresAt = updated.oauthExpiresAt,
                    credentialId = updated.id,
                    oauthClientId = updated.oauthClientId
                )
                if (!journal.write(updated.id, entry)) {
                    pendingRotations[updated.id] = entry
                }
                if (saveWithRetry(updated)) {
                    journal.clear(updated.id)
                    pendingRotations.remove(updated.id)
                } else {
                    pendingRotations[updated.id] = entry
                    FileLogger.w(TAG, "OAuth 新令牌回写失败，已保留 journal 待恢复 platform=${latest.platformId}")
                }
                FileLogger.i(TAG, "OAuth token 已刷新 platform=${latest.platformId} host=${latest.host}")
                updated
            }.onFailure {
                FileLogger.w(TAG, "OAuth token 刷新失败 platform=${latest.platformId}: ${it.message}")
            }.getOrDefault(latest)
        }
    }

    /**
     * 恢复未落盘的轮换令牌：journal/内存条目与当前凭据同 host+账号、
     * 且不旧于仓储现状时，把新令牌合并回写；回写仍失败也返回合并结果
     * （新 access token 可用，旧 refresh 已失效不能再用）。无待恢复或
     * 条目已过期（仓储已是更新的令牌）时清理并返回 null 走正常流程。
     */
    private suspend fun recoverPendingRotation(latest: GitCredential): GitCredential? {
        val entry = pendingRotations[latest.id] ?: journal.read(latest.id) ?: return null
        val stale = entry.credentialId != latest.id ||
            entry.oauthClientId != latest.oauthClientId ||
            entry.host != latest.host || entry.username != latest.username ||
            (entry.expiresAt != null && latest.oauthExpiresAt != null &&
                entry.expiresAt < latest.oauthExpiresAt) ||
            (entry.accessToken == latest.token && entry.refreshToken == latest.oauthRefreshToken)
        if (stale) {
            journal.clear(latest.id)
            pendingRotations.remove(latest.id)
            return null
        }
        val merged = latest.copy(
            token = entry.accessToken,
            oauthRefreshToken = entry.refreshToken,
            oauthExpiresAt = entry.expiresAt ?: latest.oauthExpiresAt
        )
        if (saveWithRetry(merged)) {
            journal.clear(latest.id)
            pendingRotations.remove(latest.id)
            FileLogger.i(TAG, "OAuth 轮换令牌已从 journal 恢复落盘 host=${latest.host}")
        } else {
            pendingRotations[latest.id] = entry
            FileLogger.w(TAG, "OAuth 轮换令牌恢复回写仍失败，保留 journal host=${latest.host}")
        }
        return merged
    }

    /** 回写仓储重试 3 次：轮换令牌丢失代价是重新授权，值得多试。 */
    private suspend fun saveWithRetry(credential: GitCredential): Boolean {
        repeat(3) { attempt ->
            // 保存前复查：凭据已被删除/改指时不复活、不覆盖新账号。
            val current = repository.findById(credential.id)
            if (current == null || current.host != credential.host ||
                current.username != credential.username ||
                current.platformId != credential.platformId
            ) {
                return false
            }
            val ok = runCatching { repository.save(credential) }.isSuccess
            if (ok) return true
            if (attempt < 2) kotlinx.coroutines.delay(200L * (attempt + 1))
        }
        return false
    }

    private fun refreshEndpointFor(credential: GitCredential): String? =
        GitOAuth.refreshEndpoint(
            platformId = credential.platformId,
            host = credential.host,
            port = credential.port,
            clientId = credential.oauthClientId,
            locallyConfiguredClientId = oauthAppConfigStore.load(credential.platformId).clientId
        )

    private fun isExpired(credential: GitCredential): Boolean {
        val expiresAt = credential.oauthExpiresAt ?: return false
        if (credential.oauthRefreshToken.isBlank()) return false
        if (credential.platformId != "github" && credential.oauthClientId.isBlank()) return false
        return System.currentTimeMillis() >= expiresAt - EXPIRY_SKEW_MS
    }
}
