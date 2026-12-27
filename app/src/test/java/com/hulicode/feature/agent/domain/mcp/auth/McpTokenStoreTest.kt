package com.hulicode.feature.agent.domain.mcp.auth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 令牌存储：按 issuer 读写、跨实例持久化、文件不做明文直读。 */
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
        store.putTokens("https://as.example.com", OAuthTokens("access-1", "refresh-1", 1234567890, "repo"))

        assertEquals("cid", store.getClient("https://as.example.com")?.clientId)
        assertEquals("access-1", store.getTokens("https://as.example.com")?.accessToken)
        assertEquals("refresh-1", store.getTokens("https://as.example.com")?.refreshToken)
    }

    @Test
    fun persists_across_instances_and_obfuscates_plaintext() = runBlocking {
        val (store, file) = tempStore()
        store.putTokens("issuer", OAuthTokens("secret-token"))
        assertFalse("文件不应明文包含令牌", file.readText().contains("secret-token"))
        assertTrue("文件应为密文格式", file.readText().startsWith("HULICODEENC1:"))

        val reopened = fakeCipherStore(file)
        assertEquals("secret-token", reopened.getTokens("issuer")?.accessToken)
    }

    @Test
    fun server_issuer_mapping() = runBlocking {
        val (store, _) = tempStore()
        store.putServerIssuer("github", "https://github.com/login/oauth")
        assertEquals("https://github.com/login/oauth", store.getIssuerForServer("github"))
        store.clearServerIssuer("github")
        assertNull(store.getIssuerForServer("github"))
    }
}
