package com.hulicode.feature.agent.domain.mcp.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthAudienceTest {

    @Test
    fun exactAndAncestorResource_allowed() {
        assertTrue(
            isMcpResourceAudienceAllowed(
                "https://mcp.example.com/mcp", "https://mcp.example.com/mcp"
            )
        )
        assertTrue(
            isMcpResourceAudienceAllowed(
                "https://mcp.example.com/mcp/", "https://mcp.example.com"
            )
        )
        assertTrue(
            isMcpResourceAudienceAllowed(
                "https://example.com/tenant/mcp", "https://example.com/tenant"
            )
        )
    }

    @Test
    fun crossOriginSiblingAndChildResource_rejected() {
        // 恶意 server 指向受害资源的 PRM：跨 origin 必须拒绝，防令牌重放。
        assertFalse(
            isMcpResourceAudienceAllowed(
                "https://evil.example/mcp", "https://victim.example/mcp"
            )
        )
        // 同 host 兄弟路径（其他租户）拒绝。
        assertFalse(
            isMcpResourceAudienceAllowed(
                "https://example.com/evil", "https://example.com/mcp"
            )
        )
        // 子路径声明比端点更具体也拒绝（audience 与端点不一致）。
        assertFalse(
            isMcpResourceAudienceAllowed(
                "https://example.com/mcp", "https://example.com/mcp/admin"
            )
        )
        // 路径前缀但非段边界拒绝。
        assertFalse(
            isMcpResourceAudienceAllowed(
                "https://example.com/mcp2", "https://example.com/mcp"
            )
        )
    }

    @Test
    fun queryTenantAndInvalid_rejected() {
        assertFalse(
            isMcpResourceAudienceAllowed(
                "https://example.com/mcp?tenant=a", "https://example.com/mcp"
            )
        )
        assertFalse(isMcpResourceAudienceAllowed("https://example.com/mcp", "not a url"))
        assertFalse(isMcpResourceAudienceAllowed(null, "https://example.com/mcp"))
        assertFalse(
            isMcpResourceAudienceAllowed(
                "https://example.com/mcp", "https://user:pass@example.com/mcp"
            )
        )
    }
}
