package com.hulicode.feature.agent.domain.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 局域网 MCP 端点判定：命中则手机本地直连（NO_PROXY），不经代理/远程服务器。 */
class McpPrivateEndpointTest {

    @Test
    fun lanAndLoopbackEndpointsArePrivate() {
        assertTrue(isPrivateMcpEndpoint("http://192.168.1.24:3000/mcp"))
        assertTrue(isPrivateMcpEndpoint("http://10.0.0.5:8080/sse"))
        assertTrue(isPrivateMcpEndpoint("https://172.16.0.9/mcp"))
        assertTrue(isPrivateMcpEndpoint("http://127.0.0.1:8765/mcp"))
        assertTrue(isPrivateMcpEndpoint("http://localhost:3000/mcp"))
        assertTrue(isPrivateMcpEndpoint("http://nas.local:3000/mcp"))
        assertTrue(isPrivateMcpEndpoint("http://100.100.1.1:3000/mcp")) // Tailscale CGNAT
        assertTrue(isPrivateMcpEndpoint("http://[fd00::1]:3000/mcp"))
    }

    @Test
    fun publicEndpointsKeepProxyBehavior() {
        assertFalse(isPrivateMcpEndpoint("https://api.githubcopilot.com/mcp/"))
        assertFalse(isPrivateMcpEndpoint("https://8.8.8.8/mcp"))
        assertFalse(isPrivateMcpEndpoint("https://172.32.0.1/mcp"))
        assertFalse(isPrivateMcpEndpoint("http://192.168.1.1.evil.com/mcp"))
        assertFalse(isPrivateMcpEndpoint(null))
        assertFalse(isPrivateMcpEndpoint(""))
        assertFalse(isPrivateMcpEndpoint("not a url"))
    }
}
