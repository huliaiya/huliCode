package com.hulicode.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveRedirectTest {

    private val originHeaders = setOf(
        "authorization", "x-api-key", "x-custom-auth", "accept", "user-agent", "content-type"
    )

    @Test
    fun sameHostHttps_keepsAllHeaders() {
        val strip = redirectHeadersToStrip(
            "https", "api.example.com", originHeaders,
            "https", "api.example.com", originHeaders
        )
        assertTrue(strip.isEmpty())
    }

    @Test
    fun crossHost_stripsAuthAndCustomHeadersKeepsSafe() {
        val strip = redirectHeadersToStrip(
            "https", "api.example.com", originHeaders,
            "https", "evil.example.net", originHeaders
        )
        assertEquals(setOf("authorization", "x-api-key", "x-custom-auth"), strip)
    }

    @Test
    fun httpsDowngradeSameHost_stripsSensitiveOnly() {
        val strip = redirectHeadersToStrip(
            "https", "api.example.com", originHeaders,
            "http", "api.example.com", originHeaders
        )
        assertEquals(setOf("authorization", "x-api-key"), strip)
    }

    @Test
    fun sameHostDifferentPort_stripsAuthHeaders() {
        val strip = redirectHeadersToStrip(
            "https", "api.example.com", originHeaders,
            "https", "api.example.com", originHeaders,
            originPort = 443, currentPort = 8443
        )
        assertEquals(setOf("authorization", "x-api-key", "x-custom-auth"), strip)
    }

    @Test
    fun sameHostSamePort_keepsAllHeaders() {
        val strip = redirectHeadersToStrip(
            "https", "api.example.com", originHeaders,
            "https", "api.example.com", originHeaders,
            originPort = 443, currentPort = 443
        )
        assertTrue(strip.isEmpty())
    }

    @Test
    fun crossHost_stripsSensitiveAddedMidChain() {
        val strip = redirectHeadersToStrip(
            "https", "api.example.com", originHeaders,
            "https", "cdn.example.net", originHeaders + "cookie" + "x-session-token"
        )
        assertTrue("cookie" in strip)
        assertTrue("x-session-token" in strip)
    }
}
