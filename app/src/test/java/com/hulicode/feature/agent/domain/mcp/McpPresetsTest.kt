package com.hulicode.feature.agent.domain.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpPresetsTest {
    @Test
    fun githubPresetIsOfficialRemoteEndpointWithOAuth() {
        val preset = McpPresets.github
        assertEquals("github", preset.name)
        assertTrue(McpServerConfig.isValidName(preset.name))
        assertEquals("https://api.githubcopilot.com/mcp/", preset.url)
        assertEquals(McpTransportType.STREAMABLE_HTTP, preset.type)
        assertFalse(preset.isStdio)
        assertEquals(McpAuthConfig.TYPE_OAUTH, preset.auth?.type)
        assertTrue(preset.headers.isEmpty())
        // 预设走凭据复用：GitHub 不支持动态注册，不能再让用户撞 DCR 报错。
        assertTrue(McpPresets.usesGitHubCredentialReuse(preset))
    }

    @Test
    fun gitHubOfficialEndpoint_exactHostHttpsOnly() {
        assertTrue(McpPresets.isGitHubOfficialEndpoint("https://api.githubcopilot.com/mcp/"))
        assertTrue(McpPresets.isGitHubOfficialEndpoint("https://api.githubcopilot.com/mcp"))
        assertTrue(McpPresets.isGitHubOfficialEndpoint("https://api.githubcopilot.com/mcp/readonly"))
        assertTrue(McpPresets.isGitHubOfficialEndpoint("https://API.GITHUBCOPILOT.COM:443/mcp/x/issues"))
        // 仿冒域名 / 明文 / 非默认端口 / userinfo / 非官方路径一律不算，凭据不外发。
        assertFalse(McpPresets.isGitHubOfficialEndpoint("https://api.githubcopilot.com.evil.example/mcp/"))
        assertFalse(McpPresets.isGitHubOfficialEndpoint("https://evil-api.githubcopilot.com/mcp/"))
        assertFalse(McpPresets.isGitHubOfficialEndpoint("http://api.githubcopilot.com/mcp/"))
        assertFalse(McpPresets.isGitHubOfficialEndpoint("https://api.githubcopilot.com:8443/mcp/"))
        assertFalse(McpPresets.isGitHubOfficialEndpoint("https://user@api.githubcopilot.com/mcp/"))
        assertFalse(McpPresets.isGitHubOfficialEndpoint("https://api.githubcopilot.com/other"))
        assertFalse(McpPresets.isGitHubOfficialEndpoint(null))
        assertFalse(McpPresets.isGitHubOfficialEndpoint(""))
    }

    @Test
    fun credentialReuse_respectsUserChoices() {
        val base = McpPresets.github
        // 填了自有 client_id：走浏览器 OAuth，不复用凭据。
        assertFalse(
            McpPresets.usesGitHubCredentialReuse(
                base.copy(auth = McpAuthConfig(clientId = "Iv23example"))
            )
        )
        // 显式 Authorization 请求头优先，不复用凭据。
        assertFalse(
            McpPresets.usesGitHubCredentialReuse(
                base.copy(headers = mapOf("authorization" to "Bearer pat"))
            )
        )
        // OAuth 开关关（auth 为空）：不复用。
        assertFalse(McpPresets.usesGitHubCredentialReuse(base.copy(auth = null)))
        // 改到其他端点：不复用。
        assertFalse(
            McpPresets.usesGitHubCredentialReuse(base.copy(url = "https://mcp.example.com/mcp"))
        )
    }

    @Test
    fun withDefaultGitHubAuth_onlyForOfficialEndpointWithoutAuth() {
        val bare = McpServerConfig(name = "github", url = "https://api.githubcopilot.com/mcp/")
        assertEquals(
            McpAuthConfig.TYPE_OAUTH,
            McpPresets.withDefaultGitHubAuth(bare).auth?.type
        )
        // 已有请求头令牌 / 已有 auth / 非官方端点：原样保留。
        assertNull(
            McpPresets.withDefaultGitHubAuth(
                bare.copy(headers = mapOf("Authorization" to "Bearer pat"))
            ).auth
        )
        assertEquals(
            "Iv23example",
            McpPresets.withDefaultGitHubAuth(
                bare.copy(auth = McpAuthConfig(clientId = "Iv23example"))
            ).auth?.clientId
        )
        assertNull(
            McpPresets.withDefaultGitHubAuth(
                McpServerConfig(name = "x", url = "https://mcp.example.com/mcp")
            ).auth
        )
    }
}
