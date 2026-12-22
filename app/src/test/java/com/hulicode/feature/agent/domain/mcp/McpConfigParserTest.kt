package com.hulicode.feature.agent.domain.mcp

import org.junit.Assert.assertEquals
import org.junit.Test

/** MCP 配置解析：远程传输方式由 `type` 字段决定，缺省为 Streamable HTTP。 */
class McpConfigParserTest {

    private fun parseSingle(json: String): McpServerConfig =
        McpConfigParser.parse(json).single()

    @Test
    fun remoteType_sse_mapsToLegacySse() {
        val server = parseSingle(
            """{"mcpServers":{"reqable":{"type":"sse","url":"http://127.0.0.1:9002/sse"}}}"""
        )

        assertEquals(McpTransportType.SSE, server.type)
    }

    @Test
    fun remoteType_caseInsensitive() {
        val server = parseSingle(
            """{"mcpServers":{"x":{"type":" SSE ","url":"http://localhost/sse"}}}"""
        )

        assertEquals(McpTransportType.SSE, server.type)
    }

    @Test
    fun remoteType_absent_defaultsToStreamableHttp() {
        val server = parseSingle(
            """{"mcpServers":{"x":{"url":"http://localhost/mcp"}}}"""
        )

        assertEquals(McpTransportType.STREAMABLE_HTTP, server.type)
    }

    @Test
    fun remoteType_unknownValue_defaultsToStreamableHttp() {
        val server = parseSingle(
            """{"mcpServers":{"x":{"type":"stdio","url":"http://localhost/mcp"}}}"""
        )

        assertEquals(McpTransportType.STREAMABLE_HTTP, server.type)
    }

    @Test
    fun stdioServer_keepsDefaultType() {
        val server = parseSingle(
            """{"mcpServers":{"x":{"command":"npx","args":["-y","server"]}}}"""
        )

        assertEquals(McpTransportType.STREAMABLE_HTTP, server.type)
        assertEquals(false, server.isSse)
    }

    @Test
    fun disabledField_trueMapsToDisabled() {
        val server = parseSingle(
            """{"mcpServers":{"baota-mcp":{"url":"https://1.2.3.4:8765/bt-mcp-x/mcp","headers":{"Authorization":"Bearer token"},"disabled":true}}}"""
        )

        assertEquals(false, server.enabled)
        assertEquals("Bearer token", server.headers["Authorization"])
    }

    @Test
    fun transportField_streamableHttpMapsToStreamableHttp() {
        val server = parseSingle(
            """{"mcpServers":{"baota-mcp":{"url":"https://1.2.3.4:8765/bt-mcp-x/mcp","transport":"streamable-http"}}}"""
        )

        assertEquals(McpTransportType.STREAMABLE_HTTP, server.type)
    }

    @Test
    fun remoteUrl_winsOverCommandAndIsNotStdio() {
        val server = parseSingle(
            """{"mcpServers":{"remote":{"command":"npx","args":["-y","mcp-remote","https://example.com/mcp"],"url":"https://example.com/mcp"}}}"""
        )

        assertEquals("https://example.com/mcp", server.url)
        assertEquals(false, server.isStdio)
    }
}
