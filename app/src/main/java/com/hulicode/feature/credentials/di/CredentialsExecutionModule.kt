package com.hulicode.feature.credentials.di

import com.hulicode.core.net.GitHubTokenLookup
import com.hulicode.feature.credentials.data.CredentialInjectSettingsRepository
import com.hulicode.feature.agent.domain.tool.credential.GitHubRepoPort
import com.hulicode.feature.credentials.data.GitHubRepoService
import com.hulicode.feature.credentials.data.OAuthTokenRefresher
import com.hulicode.feature.credentials.data.remote.CredentialVerifierImpl
import com.hulicode.feature.credentials.domain.model.CredentialVerifier
import com.hulicode.feature.credentials.domain.repository.CredentialRepository
import com.hulicode.feature.execution.domain.SshCredentialSource
import com.hulicode.feature.execution.domain.SshGitCredential
import com.hulicode.feature.workspace.domain.CredentialInjectSettings
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** 把 App 保存的全部 Git 凭据按 execution 自有模型提供给远程注入。 */
@Singleton
class RepositorySshCredentialSource @Inject constructor(
    private val repository: CredentialRepository,
    private val oauthRefresher: OAuthTokenRefresher,
    private val injectSettings: CredentialInjectSettingsRepository
) : SshCredentialSource {

    override suspend fun shouldAutoInject(host: String, port: Int, username: String): Boolean =
        injectSettings.isAutoInjectEnabled(injectSettings.serverKey(host, port, username))

    /**
     * 全部已保存的 HTTPS Git 凭证，每 host（含非默认端口）确定性取一条
     * （同 host 多账号按 username 排序取首，其余令牌不上传远程）。
     * 远程任意仓库 git push/clone 都能命中，不再只注入当前仓库所属平台。
     */
    override suspend fun gitCredentials(): List<SshGitCredential> {
        val byHost = repository.getAll().first()
            .filter { cred ->
                cred.token.isNotBlank() &&
                    cred.authType != com.hulicode.feature.credentials.domain.model.GitCredentialAuthType.SSH
            }
            .groupBy { it.hostKey }
            .values
            .mapNotNull { sameHost -> sameHost.sortedBy { it.username.lowercase() }.firstOrNull() }
            .sortedBy { it.hostKey }
        return byHost.mapNotNull { cred ->
            val refreshed = oauthRefresher.refreshIfExpired(cred)
            refreshed.token.takeIf { it.isNotBlank() }?.let { token ->
                SshGitCredential(host = refreshed.hostKey, username = refreshed.username, token = token)
            }
        }
    }

    override suspend fun gitCredentialsFor(platformId: String?, host: String?): List<SshGitCredential> {
        // host 形如 host 或 host:port：端口参与精确匹配，平台给定也须一致；
        // 无明确 host 时不注入任何凭据（不按平台整批上传全部账号）。
        val raw = host?.trim()?.lowercase().orEmpty()
        if (raw.isBlank()) return emptyList()
        val targetHost = raw.substringBefore(':')
        val targetPort = raw.substringAfter(':', "").toIntOrNull() ?: 443
        if (targetHost.isBlank()) return emptyList()
        val matched = repository.getAll().first()
            .filter { cred ->
                cred.token.isNotBlank() &&
                    cred.authType != com.hulicode.feature.credentials.domain.model.GitCredentialAuthType.SSH &&
                    cred.host.equals(targetHost, ignoreCase = true) &&
                    (cred.port ?: 443) == targetPort &&
                    (platformId.isNullOrBlank() ||
                        cred.platformId.equals(platformId, ignoreCase = true))
            }
            // 同 host 多账号只注入确定的一条（按 username 排序取首），
            // 其余账号令牌不上传远程。
            .sortedBy { it.username.lowercase() }
            .firstOrNull() ?: return emptyList()
        val refreshed = oauthRefresher.refreshIfExpired(matched)
        if (refreshed.token.isBlank()) return emptyList()
        return listOf(
            SshGitCredential(host = refreshed.hostKey, username = refreshed.username, token = refreshed.token)
        )
    }
}

/** 把 GitHub 凭据里的 token 按 core 端口暴露给 GitHubApi；宿主凭据本身不离开 credentials。 */
@Singleton
class RepositoryGitHubTokenLookup @Inject constructor(
    private val repository: CredentialRepository,
    private val oauthRefresher: OAuthTokenRefresher
) : GitHubTokenLookup {

    override suspend fun tokenFor(host: String): String? =
        repository.findForHost(host)
            ?.let { oauthRefresher.refreshIfExpired(it) }
            ?.token?.takeIf { it.isNotBlank() }
}

/** 把「自动注入凭证」的服务器开关按 workspace 端口暴露。 */
@Singleton
class RepositoryCredentialInjectSettings @Inject constructor(
    private val repository: CredentialInjectSettingsRepository
) : CredentialInjectSettings {

    override fun serverKey(host: String, port: Int, username: String): String =
        repository.serverKey(host, port, username)

    override fun isAutoInjectEnabled(serverKey: String): Boolean = repository.isAutoInjectEnabled(serverKey)
}

@Module
@InstallIn(SingletonComponent::class)
object CredentialsExecutionModule {

    @Provides
    @Singleton
    fun provideSshCredentialSource(impl: RepositorySshCredentialSource): SshCredentialSource = impl

    @Provides
    @Singleton
    fun provideGitHubTokenLookup(impl: RepositoryGitHubTokenLookup): GitHubTokenLookup = impl

    @Provides
    @Singleton
    fun provideGitHubRepoPort(impl: GitHubRepoService): GitHubRepoPort = impl

    @Provides
    @Singleton
    fun provideCredentialInjectSettings(impl: RepositoryCredentialInjectSettings): CredentialInjectSettings = impl

    @Provides
    @Singleton
    fun provideCredentialVerifier(impl: CredentialVerifierImpl): CredentialVerifier = impl
}
