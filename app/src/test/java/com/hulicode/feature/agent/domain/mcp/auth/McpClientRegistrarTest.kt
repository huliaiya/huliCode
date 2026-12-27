package com.hulicode.feature.agent.domain.mcp.auth

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class McpClientRegistrarTest {

    private fun tempStore(): Pair<McpTokenStore, File> {
        val file = File.createTempFile("mcp-oauth-reg", ".json")
        file.delete()
        return McpTokenStore(file) to file
    }

    @Test
    fun preregistered_clientId_overrides_stale_cache() = runBlocking {
        val (store, _) = tempStore()
        val registrar = McpClientRegistrar(OkHttpClient(), store)
        val metadata = AuthorizationServerMetadata(issuer = "https://github.com/login/oauth")

        // 第一次使用了错误的/旧的 clientId
        val first = registrar.resolveClient(
            issuer = "https://github.com/login/oauth",
            metadata = metadata,
            redirectUri = "http://127.0.0.1:8765/callback",
            preRegisteredClientId = "v23likIO5f2MvtjrHZq"
        )
        assertEquals("v23likIO5f2MvtjrHZq", first?.clientId)

        // 用户在配置中更新为正确的 clientId，应覆盖旧缓存而不是死抱旧值
        val second = registrar.resolveClient(
            issuer = "https://github.com/login/oauth",
            metadata = metadata,
            redirectUri = "http://127.0.0.1:8765/callback",
            preRegisteredClientId = "Iv23lirqBv55N7kHJNZR"
        )
        assertEquals("Iv23lirqBv55N7kHJNZR", second?.clientId)
        assertEquals("Iv23lirqBv55N7kHJNZR", store.getClient("https://github.com/login/oauth", "Iv23lirqBv55N7kHJNZR")?.clientId)
    }

    @Test
    fun cached_client_used_when_no_preregistered_id() = runBlocking {
        val (store, _) = tempStore()
        val registrar = McpClientRegistrar(OkHttpClient(), store)
        val metadata = AuthorizationServerMetadata(issuer = "https://github.com/login/oauth")

        store.putClient(
            OAuthClientRegistration(
                issuer = "https://github.com/login/oauth",
                clientId = "Iv23lirqBv55N7kHJNZR",
                clientSecret = null,
                redirectUri = "http://127.0.0.1:8765/callback",
                dynamic = true
            )
        )

        val resolved = registrar.resolveClient(
            issuer = "https://github.com/login/oauth",
            metadata = metadata,
            redirectUri = "http://127.0.0.1:8765/callback",
            preRegisteredClientId = null
        )
        assertEquals("Iv23lirqBv55N7kHJNZR", resolved?.clientId)
    }

    @Test
    fun preregistered_client_not_reused_by_other_config() = runBlocking {
        val (store, _) = tempStore()
        val registrar = McpClientRegistrar(OkHttpClient(), store)
        val metadata = AuthorizationServerMetadata(issuer = "https://as.example.com")
        // 另一配置的预注册 client_id 不得被无 client_id 的配置串用：
        // 无动态注册端点时应返回 null 引导填写，而不是借用别人的客户端身份。
        store.putClient(
            OAuthClientRegistration(
                issuer = "https://as.example.com",
                clientId = "someone-elses-cid",
                clientSecret = null,
                redirectUri = "http://127.0.0.1:8765/callback",
                dynamic = false
            )
        )
        val resolved = registrar.resolveClient(
            issuer = "https://as.example.com",
            metadata = metadata,
            redirectUri = "http://127.0.0.1:8765/callback",
            preRegisteredClientId = null
        )
        org.junit.Assert.assertNull(resolved)
    }
}
