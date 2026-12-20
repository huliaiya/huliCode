package com.hulicode.di

import com.hulicode.feature.execution.domain.ContainerInstaller
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Named
import javax.inject.Singleton

/**
 * MCP OAuth 的依赖绑定。令牌与客户端信息落在与 mcp.json 同级的 hulicode 目录下，
 * 限定符 `mcpOAuthFile` 与 [com.hulicode.feature.agent.domain.mcp.auth.McpTokenStore] 的构造参数一致。
 */
@Module
@InstallIn(SingletonComponent::class)
object McpAuthModule {

    @Provides
    @Singleton
    @Named("mcpOAuthFile")
    fun provideMcpOAuthFile(containerInstaller: ContainerInstaller): File =
        File(containerInstaller.hulicodeDir, "mcp-oauth.json")
}
