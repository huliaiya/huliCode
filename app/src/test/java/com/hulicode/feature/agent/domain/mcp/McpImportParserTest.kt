package com.hulicode.feature.agent.domain.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 粘贴文本导入：远程地址不桥接本地，本地命令才走 stdio。 */
class McpImportParserTest {

    @Test
    fun standardJson_remoteWithHeaders() {
        val server = McpImportParser.parseText(
            """{"mcpServers":{"bt-panel":{"url":"https://1.2.3.4:8765/bt-mcp-x/mcp","headers":{"Authorization":"Bearer t"}}}}"""
        ).single()
        assertEquals("bt-panel", server.name)
        assertFalse(server.isStdio)
        assertEquals("Bearer t", server.headers["Authorization"])
    }

    @Test
    fun promptTextWithFencedJson_remote() {
        val server = McpImportParser.parseText(
            """
            帮我添加这个 MCP：
            ```json
            {"mcpServers":{"demo":{"url":"https://mcp.example.com/mcp"}}}
            ```
            """.trimIndent()
        ).single()
        assertFalse(server.isStdio)
        assertEquals("https://mcp.example.com/mcp", server.url)
    }

    @Test
    fun singleObjectAndNameMap() {
        assertFalse(McpImportParser.parseText("""{"name":"a","url":"https://x.example/mcp"}""").single().isStdio)
        val mapped = McpImportParser.parseText("""{"bt-panel":{"command":"/root/.btmcp/bin/btmcp","args":["serve"]}}""").single()
        assertTrue(mapped.isStdio)
        assertEquals(listOf("serve"), mapped.args)
    }

    @Test
    fun plainUrlWithAuthHeader_isRemote() {
        val server = McpImportParser.parseText(
            "地址 https://mcp.example.com/mcp\nAuthorization: Bearer abc",
            defaultName = "bt-panel"
        ).single()
        assertFalse(server.isStdio)
        assertEquals("bt-panel", server.name)
        assertEquals("Bearer abc", server.headers["Authorization"])
    }

    @Test
    fun plainLocalCommand_isStdio() {
        val server = McpImportParser.parseText("/root/.btmcp/bin/btmcp serve", defaultName = "bt-panel").single()
        assertTrue(server.isStdio)
        assertEquals("/root/.btmcp/bin/btmcp", server.command)
        assertEquals(listOf("serve"), server.args)
    }

    @Test
    fun npxWrapper_unwrappedToRemote() {
        val server = McpImportParser.parseText(
            """{"mcpServers":{"r":{"command":"npx","args":["-y","mcp-remote","https://mcp.example.com/mcp","--header","Authorization: Bearer t"]}}}"""
        ).single()
        assertFalse(server.isStdio)
        assertEquals("https://mcp.example.com/mcp", server.url)
        assertEquals("Bearer t", server.headers["Authorization"])
    }

    @Test
    fun envPrefixCommand_keepsEnv() {
        val server = McpImportParser.parseText("API_KEY=xyz npx -y @modelcontextprotocol/server-xxx").single()
        assertTrue(server.isStdio)
        assertEquals("xyz", server.env["API_KEY"])
        assertEquals("npx", server.command)
    }

    @Test
    fun gitHubOfficialEndpoint_getsDefaultOAuthForCredentialReuse() {
        // GitHub 不支持动态注册：导入官方端点自动开 OAuth，连接复用凭证页一键授权。
        val server = McpImportParser.parseText(
            """{"mcpServers":{"github":{"url":"https://api.githubcopilot.com/mcp/"}}}"""
        ).single()
        assertEquals(McpAuthConfig.TYPE_OAUTH, server.auth?.type)
        assertTrue(McpPresets.usesGitHubCredentialReuse(server))
        // 带 PAT 请求头导入时不强加 OAuth。
        val withPat = McpImportParser.parseText(
            "https://api.githubcopilot.com/mcp/\nAuthorization: Bearer pat"
        ).single()
        assertEquals(null, withPat.auth)
    }

    @Test
    fun garbage_returnsEmpty() {
        assertTrue(McpImportParser.parseText("你好，帮我看看").isEmpty())
    }
}
