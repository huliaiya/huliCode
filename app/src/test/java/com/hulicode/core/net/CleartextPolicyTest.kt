package com.hulicode.core.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CleartextPolicyTest {

    @Test
    fun privateHosts_allowedCleartext() {
        // 用户报障场景：局域网模型服务。
        assertTrue(isCleartextAllowed("http://192.168.1.24:3000/v1/chat/completions".toHttpUrl()))
        assertTrue(isPrivateOrLoopbackHost("10.0.0.5"))
        assertTrue(isPrivateOrLoopbackHost("172.16.0.1"))
        assertTrue(isPrivateOrLoopbackHost("172.31.255.254"))
        assertTrue(isPrivateOrLoopbackHost("127.0.0.1"))
        assertTrue(isPrivateOrLoopbackHost("169.254.1.1"))
        assertTrue(isPrivateOrLoopbackHost("100.100.1.1")) // Tailscale CGNAT
        assertTrue(isPrivateOrLoopbackHost("localhost"))
        assertTrue(isPrivateOrLoopbackHost("nas.local"))
        assertTrue(isPrivateOrLoopbackHost("::1"))
        assertTrue(isPrivateOrLoopbackHost("fd00::1"))
        assertTrue(isPrivateOrLoopbackHost("fe80::1"))
        assertTrue(isPrivateOrLoopbackHost("::ffff:192.168.1.24"))
    }

    @Test
    fun publicHosts_cleartextRejectedHttpsAllowed() {
        assertFalse(isCleartextAllowed("http://example.com/v1".toHttpUrl()))
        assertFalse(isCleartextAllowed("http://8.8.8.8/v1".toHttpUrl()))
        assertFalse(isCleartextAllowed("http://172.32.0.1/v1".toHttpUrl()))
        assertFalse(isCleartextAllowed("http://192.169.1.1/v1".toHttpUrl()))
        assertFalse(isPrivateOrLoopbackHost("010.0.0.1")) // 前导零八进制歧义
        assertFalse(isPrivateOrLoopbackHost("192.168.1.1.evil.com"))
        assertTrue(isCleartextAllowed("https://example.com/v1".toHttpUrl()))
        assertTrue(isCleartextAllowed("https://8.8.8.8/v1".toHttpUrl()))
    }
}
