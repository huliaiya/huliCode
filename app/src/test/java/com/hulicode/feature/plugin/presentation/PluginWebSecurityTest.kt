package com.hulicode.feature.plugin.presentation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginWebSecurityTest {

    @Test
    fun htmlResponseCarriesContentSecurityPolicy() {
        assertEquals(HTML_CONTENT_SECURITY_POLICY, contentSecurityPolicyForMime("text/html"))
    }

    @Test
    fun nonHtmlResponsesDoNotCarryContentSecurityPolicy() {
        assertNull(contentSecurityPolicyForMime("text/css"))
        assertNull(contentSecurityPolicyForMime("application/javascript"))
        assertNull(contentSecurityPolicyForMime("application/json"))
        assertNull(contentSecurityPolicyForMime("image/png"))
        assertNull(contentSecurityPolicyForMime("application/octet-stream"))
    }

    @Test
    fun contentSecurityPolicyBlocksRemoteScriptsAndFrames() {
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "script-src 'self' 'unsafe-inline' 'unsafe-eval'"
            )
        )
        assertFalse(HTML_CONTENT_SECURITY_POLICY.contains("script-src 'self' https:"))
        assertTrue(HTML_CONTENT_SECURITY_POLICY.contains("frame-src 'none'"))
        assertTrue(HTML_CONTENT_SECURITY_POLICY.contains("object-src 'none'"))
        assertTrue(HTML_CONTENT_SECURITY_POLICY.contains("base-uri 'none'"))
        assertTrue(HTML_CONTENT_SECURITY_POLICY.contains("frame-ancestors 'none'"))
        // 明文 http 与远程样式/字体不再放行
        assertFalse(HTML_CONTENT_SECURITY_POLICY.contains("http:"))
        assertFalse(HTML_CONTENT_SECURITY_POLICY.contains("style-src 'self' 'unsafe-inline' https:"))
    }

    @Test
    fun contentSecurityPolicyKeepsRequiredSources() {
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "default-src 'self' data: blob:"
            )
        )
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "style-src 'self' 'unsafe-inline' data:"
            )
        )
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "img-src 'self' data: blob: https:"
            )
        )
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "font-src 'self' data:"
            )
        )
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "media-src 'self' data: blob: https:"
            )
        )
        assertTrue(
            HTML_CONTENT_SECURITY_POLICY.contains(
                "connect-src 'self' https:"
            )
        )
    }

    @Test
    fun mainFrameFromVirtualOriginIsTrusted() {
        assertTrue(isTrustedBridgeFrame(true, "https", PluginWebBridgeInstaller.virtualHost("test.plugin"), -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertTrue(isTrustedBridgeFrame(true, "HTTPS", PluginWebBridgeInstaller.virtualHost("test.plugin").uppercase(), 443, PluginWebBridgeInstaller.virtualHost("test.plugin")))
    }

    @Test
    fun subFramesAreRejected() {
        assertFalse(isTrustedBridgeFrame(false, "https", PluginWebBridgeInstaller.virtualHost("test.plugin"), -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertFalse(isTrustedBridgeFrame(false, "https", PluginWebBridgeInstaller.virtualHost("test.plugin"), 443, PluginWebBridgeInstaller.virtualHost("test.plugin")))
    }

    @Test
    fun foreignOriginsAreRejected() {
        assertFalse(isTrustedBridgeFrame(true, "http", PluginWebBridgeInstaller.virtualHost("test.plugin"), -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertFalse(isTrustedBridgeFrame(true, "https", "evil.example", -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertFalse(isTrustedBridgeFrame(true, "https", PluginWebBridgeInstaller.virtualHost("test.plugin") + ".evil.example", -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertFalse(isTrustedBridgeFrame(true, "https", PluginWebBridgeInstaller.virtualHost("test.plugin"), 8443, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertFalse(isTrustedBridgeFrame(true, "https", PluginWebBridgeInstaller.virtualHost("test.plugin"), 80, PluginWebBridgeInstaller.virtualHost("test.plugin")))
    }

    @Test
    fun perPluginOriginsDifferAndCrossPluginBridgeRejected() {
        val a = PluginWebBridgeInstaller.virtualHost("test.a")
        val b = PluginWebBridgeInstaller.virtualHost("test.b")
        assertFalse(a == b)
        assertTrue(a.endsWith(".plugin.hulicode.invalid"))
        assertFalse(isTrustedBridgeFrame(true, "https", b, -1, a))
        // WebSocket 不经拦截器做私网校验，CSP 不放行 wss:
        assertFalse(HTML_CONTENT_SECURITY_POLICY.contains("wss:"))
    }

    @Test
    fun missingOriginIsRejected() {
        assertFalse(isTrustedBridgeFrame(true, null, null, -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
        assertFalse(isTrustedBridgeFrame(true, "about", "", -1, PluginWebBridgeInstaller.virtualHost("test.plugin")))
    }
}
