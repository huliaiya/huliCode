package com.hulicode.di

import android.content.Context
import com.hulicode.core.util.FileLogger
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.nio.file.Files
import javax.inject.Named
import javax.inject.Singleton

/**
 * MCP OAuth 的依赖绑定。令牌与 client_secret 落在宿主私有目录
 * `filesDir/credentials-private/mcp-oauth.json`（与凭据真源同目录，
 * **不**经 PRoot -b 绑定进容器），整文件 Keystore 加密（见 McpTokenStore）。
 * 旧版位于容器绑定目录 `filesDir/hulicode/mcp-oauth.json`（容器可读全部令牌），
 * 首次提供时迁入私有目录并删除旧文件；私有目录已有文件时以私有为准、旧文件直接删。
 * 限定符 `mcpOAuthFile` 与 McpTokenStore 的构造参数一致。
 */
@Module
@InstallIn(SingletonComponent::class)
object McpAuthModule {

    private const val TAG = "McpAuthModule"
    private const val FILE_NAME = "mcp-oauth.json"
    // 与 CredentialPrivateDir.DIR_NAME 保持一致（di 层不反向依赖 credentials data）。
    private const val PRIVATE_DIR_NAME = "credentials-private"
    private const val LEGACY_DIR_NAME = "hulicode"

    @Provides
    @Singleton
    @Named("mcpOAuthFile")
    fun provideMcpOAuthFile(@ApplicationContext context: Context): File {
        val privateDir = File(context.filesDir, PRIVATE_DIR_NAME).apply { mkdirs() }
        val target = File(privateDir, FILE_NAME)
        val legacy = File(File(context.filesDir, LEGACY_DIR_NAME), FILE_NAME)
        if (Files.isSymbolicLink(legacy.toPath()) || legacy.isFile) {
            runCatching {
                if (!target.isFile && !Files.isSymbolicLink(legacy.toPath())) {
                    legacy.copyTo(target, overwrite = false)
                }
                legacy.delete()
                FileLogger.i(TAG, "MCP OAuth 令牌已迁出容器绑定目录")
            }.onFailure {
                FileLogger.w(TAG, "迁移 MCP OAuth 令牌失败: ${it.message}")
            }
        }
        return target
    }
}
