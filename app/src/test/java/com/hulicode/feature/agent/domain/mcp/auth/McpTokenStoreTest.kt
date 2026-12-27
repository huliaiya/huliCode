package com.hulicode.feature.agent.domain.mcp.auth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 令牌存储：按 (issuer, resource URL, client_id) 绑定读写、跨实例持久化、文件不做明文直读。 */
class McpTokenStoreTest {

    private fun tempStore(): Pair<McpTokenStore, File> {
        val file = File.createTempFile("mcp-oauth", ".json")
        file.delete()
        return fakeCipherStore(file) to file
    }

    /** JVM 无 Android Keystore，注入带密文前缀的替身加解密。 */
    private fun fakeCipherStore(file: File): McpTokenStore = McpTokenStore(file).apply {
        encryptor = { plain ->
            "HULICODEENC1:" + java.util.Base64.getEncoder()
                .encodeToString(plain.toByteArray(Charsets.UTF_8).reversedArray())
        }
        decryptor = { encrypted ->
            String(
                java.util.Base64.getDecoder()
                    .decode(encrypted.removePrefix("HULICODEENC1:")).reversedArray(),
                Charsets.UTF_8
            )
        }
    }

    private fun binding(
        resource: String = "https://mcp.example.com/mcp",
        clientId: String = "cid",
        issuer: String = "https://as.example.com"
    ) = McpServerAuthBinding(issuer, resource, clientId, "https://as.example.com/token")

    @Test
    fun client_and_tokens_roundtrip() = runBlocking {
        val (store, _) = tempStore()
        store.putClient(
            OAuthClientRegistration(
                issuer = "https://as.example.com",
                clientId = "cid",
                clientSecret = null,
                redirectUri = "http://127.0.0.1:8765/callback"
            )
        )
        store.putTokens(binding(), OAuthTokens("access-1", "refresh-1", 1234567890, "repo"))

        assertEquals("cid", store.getClient("https://as.example.com", "cid")?.clientId)
        assertEquals("access-1", store.getTokens(binding())?.accessToken)
        assertEquals("refresh-1", store.getTokens(binding())?.refreshToken)
    }

    @Test
    fun persists_across_instances_and_obfuscates_plaintext() = runBlocking {
        val (store, file) = tempStore()
        store.putTokens(binding(), OAuthTokens("secret-token"))
        assertFalse("文件不应明文包含令牌", file.readText().contains("secret-token"))
        assertTrue("文件应为密文格式", file.readText().startsWith("HULICODEENC1:"))

        val reopened = fakeCipherStore(file)
        assertEquals("secret-token", reopened.getTokens(binding())?.accessToken)
    }

    @Test
    fun tokens_not_shared_across_resource_or_client() = runBlocking {
        val (store, _) = tempStore()
        store.putTokens(binding(), OAuthTokens("access-1"))
        // 同 issuer、不同 resource URL：不得串用。
        assertNull(store.getTokens(binding(resource = "https://other.example.com/mcp")))
        // 同 issuer 同 resource、不同 client_id：不得串用。
        assertNull(store.getTokens(binding(clientId = "other-cid")))
        // URL 规范化等价（尾随斜杠/默认端口/host 大小写）仍命中同一绑定。
        assertEquals(
            "access-1",
            store.getTokens(binding(resource = "https://MCP.example.com:443/mcp/"))?.accessToken
        )
    }

    @Test
    fun logout_one_server_keeps_same_issuer_other_server() = runBlocking {
        val (store, _) = tempStore()
        val a = binding(resource = "https://a.example.com/mcp", clientId = "cid-a")
        val b = binding(resource = "https://b.example.com/mcp", clientId = "cid-b")
        store.putClient(OAuthClientRegistration(a.issuer, "cid-a", null, "http://127.0.0.1:8765/callback"))
        store.putClient(OAuthClientRegistration(b.issuer, "cid-b", null, "http://127.0.0.1:8765/callback"))
        store.putTokens(a, OAuthTokens("access-a"))
        store.putTokens(b, OAuthTokens("access-b"))
        store.putBinding("server-a", a)
        store.putBinding("server-b", b)

        store.clearBinding("server-a")

        assertNull(store.getBinding("server-a"))
        assertNull(store.getTokens(a))
        assertNull(store.getClient(a.issuer, "cid-a"))
        // 同 issuer 的另一 server 令牌与客户端注册不受连带。
        assertEquals(b, store.getBinding("server-b"))
        assertEquals("access-b", store.getTokens(b)?.accessToken)
        assertEquals("cid-b", store.getClient(b.issuer, "cid-b")?.clientId)
    }

    @Test
    fun shared_binding_tokens_survive_until_last_logout() = runBlocking {
        val (store, _) = tempStore()
        val shared = binding()
        store.putTokens(shared, OAuthTokens("access-1"))
        store.putBinding("one", shared)
        store.putBinding("two", shared)

        store.clearBinding("one")
        assertEquals("access-1", store.getTokens(shared)?.accessToken)

        store.clearBinding("two")
        assertNull(store.getTokens(shared))
    }

    @Test
    fun rebinding_to_new_url_cleans_old_tokens() = runBlocking {
        val (store, _) = tempStore()
        val old = binding()
        val new = binding(resource = "https://new.example.com/mcp")
        store.putTokens(old, OAuthTokens("access-old"))
        store.putBinding("srv", old)
        store.putTokens(new, OAuthTokens("access-new"))
        store.putBinding("srv", new)

        assertEquals(new, store.getBinding("srv"))
        assertNull("改 URL 后旧令牌应清理", store.getTokens(old))
        assertEquals("access-new", store.getTokens(new)?.accessToken)
    }
}
