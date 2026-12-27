package com.hulicode.feature.credentials.di

import com.hulicode.core.net.GitHubTokenLookup
import com.hulicode.feature.credentials.data.CredentialInjectSettingsRepository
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
    private val oauthRefresher: OAuthTokenRefresher
) : SshCredentialSource {

    override suspend fun gitCredentials(): List<SshGitCredential> =
        repository.getAll().first()
            .filter { it.token.isNotBlank() }
            // 注入远程前先刷新过期 OAuth token，避免把过期 token 写到服务器。
            .map { oauthRefresher.refreshIfExpired(it) }
            .map { SshGitCredential(host = it.hostKey, username = it.username, token = it.token) }

    override suspend fun gitCredentialsFor(platformId: String?, host: String?): List<SshGitCredential> {
        val normalizedHost = host?.trim()?.lowercase()?.substringBefore(':').orEmpty()
        return repository.getAll().first()
            .map { oauthRefresher.refreshIfExpired(it) }
            .filter { cred ->
                if (cred.token.isBlank()) return@filter false
                val hostMatches = normalizedHost.isNotBlank() && cred.host.equals(normalizedHost, ignoreCase = true)
                val platformMatches = !platformId.isNullOrBlank() && cred.platformId.equals(platformId, ignoreCase = true)
                if (normalizedHost.isNotBlank()) hostMatches else platformMatches
            }
            .map { SshGitCredential(host = it.hostKey, username = it.username, token = it.token) }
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
    fun provideCredentialInjectSettings(impl: RepositoryCredentialInjectSettings): CredentialInjectSettings = impl

    @Provides
    @Singleton
    fun provideCredentialVerifier(impl: CredentialVerifierImpl): CredentialVerifier = impl
}
