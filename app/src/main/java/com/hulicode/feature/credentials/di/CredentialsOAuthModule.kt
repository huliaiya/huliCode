package com.hulicode.feature.credentials.di

import com.hulicode.feature.credentials.data.remote.GitHubDeviceFlowClient
import com.hulicode.feature.credentials.data.remote.GitOAuthClient
import com.hulicode.feature.credentials.domain.GitHubDeviceFlowPort
import com.hulicode.feature.credentials.domain.GitOAuthPort
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Git OAuth 领域端口绑定：presentation 只依赖 domain 端口，不触碰 data.remote 实现。 */
@Module
@InstallIn(SingletonComponent::class)
object CredentialsOAuthModule {

    @Provides
    @Singleton
    fun provideGitOAuthPort(impl: GitOAuthClient): GitOAuthPort = impl

    @Provides
    @Singleton
    fun provideGitHubDeviceFlowPort(impl: GitHubDeviceFlowClient): GitHubDeviceFlowPort = impl
}
