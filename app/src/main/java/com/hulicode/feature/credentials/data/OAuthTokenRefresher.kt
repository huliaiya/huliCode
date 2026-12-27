package com.hulicode.feature.credentials.data

import com.hulicode.core.util.FileLogger
import com.hulicode.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.hulicode.feature.credentials.data.remote.GitOAuthClient
import com.hulicode.feature.credentials.domain.model.GitCredential
import com.hulicode.feature.credentials.domain.model.GitOAuth
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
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
 */
@Singleton
class OAuthTokenRefresher @Inject constructor(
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

    /** token 未过期或无 refresh 信息时原样返回；过期则刷新、保存并返回新凭据。 */
    suspend fun refreshIfExpired(credential: GitCredential): GitCredential {
        // 平台与 host 不匹配（如备份塞入的 gitlab 平台 + 第三方 host）绝不刷新，
        // 否则官方新 token 会被回填给第三方 host。自建 GitLab 实例凭本机
        // OAuth 应用配置作信任锚放行，端点走该实例自己的 /oauth/token。
        if (refreshEndpointFor(credential) == null) return credential
        if (!isExpired(credential)) return credential
        val lock = locks.getOrPut(credential.id) { Mutex() }
        return lock.withLock {
            // 锁内重读：并发调用可能已刷新过。
            val latest = repository.findById(credential.id) ?: credential
            val endpoint = refreshEndpointFor(latest) ?: return@withLock latest
            if (!isExpired(latest)) return@withLock latest
            runCatching {
                val tokens = when (latest.platformId) {
                    "github" -> gitHubClient.refreshAccessToken(latest.oauthRefreshToken)
                    else -> gitOAuthClient.refresh(
                        platformId = latest.platformId,
                        clientId = latest.oauthClientId,
                        clientSecret = oauthAppConfigStore.load(latest.platformId).clientSecret,
                        refreshToken = latest.oauthRefreshToken,
                        endpoint = endpoint
                    )
                }
                val updated = latest.copy(
                    token = tokens.accessToken,
                    oauthRefreshToken = tokens.refreshToken.ifBlank { latest.oauthRefreshToken },
                    oauthExpiresAt = GitOAuth.expiresAt(System.currentTimeMillis(), tokens.expiresInSeconds)
                )
                repository.save(updated)
                FileLogger.i(TAG, "OAuth token 已刷新 platform=${latest.platformId} host=${latest.host}")
                updated
            }.onFailure {
                FileLogger.w(TAG, "OAuth token 刷新失败 platform=${latest.platformId}: ${it.message}")
            }.getOrDefault(latest)
        }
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
