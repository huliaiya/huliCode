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
        assertTrue(isPrivateOrLoopbackHost("router.home.arpa"))
        assertTrue(isPrivateOrLoopbackHost("::1"))
        assertTrue(isPrivateOrLoopbackHost("fd00::1"))
        assertTrue(isPrivateOrLoopbackHost("fe80::1"))
        assertTrue(isPrivateOrLoopbackHost("::ffff:192.168.1.24"))
        // IPv4-mapped 十六进制写法与点分写法等价。
        assertTrue(isPrivateOrLoopbackHost("::ffff:c0a8:101")) // 192.168.1.1
        assertTrue(isPrivateOrLoopbackHost("0:0:0:0:0:ffff:c0a8:0101"))
        assertTrue(isPrivateOrLoopbackHost("::ffff:0a00:0005")) // 10.0.0.5
    }

    @Test
    fun narrowedSuffixes_noLongerAllowedCleartext() {
        // 无标准保留依据的内网命名习惯后缀不再放行明文（https 不受影响）。
        for (host in listOf("nas.lan", "git.corp", "svc.internal", "wiki.intranet")) {
            assertFalse(host, isPrivateOrLoopbackHost(host))
            assertFalse(host, isCleartextAllowed("http://$host/v1".toHttpUrl()))
            assertTrue(host, isCleartextAllowed("https://$host/v1".toHttpUrl()))
        }
        // 后缀须是完整标签：evil-local / local.evil.com 不算。
        assertFalse(isPrivateOrLoopbackHost("nas.evil-local"))
        assertFalse(isPrivateOrLoopbackHost("nas.local.evil.com"))
        assertFalse(isPrivateOrLoopbackHost("home.arpa.evil.com"))
    }

    @Test
    fun publicHosts_cleartextRejectedHttpsAllowed() {
        assertFalse(isCleartextAllowed("http://example.com/v1".toHttpUrl()))
        assertFalse(isCleartextAllowed("http://8.8.8.8/v1".toHttpUrl()))
        assertFalse(isCleartextAllowed("http://172.32.0.1/v1".toHttpUrl()))
        assertFalse(isCleartextAllowed("http://192.169.1.1/v1".toHttpUrl()))
        assertFalse(isPrivateOrLoopbackHost("010.0.0.1")) // 前导零八进制歧义
        assertFalse(isPrivateOrLoopbackHost("192.168.1.1.evil.com"))
        // 公网 IPv4-mapped（点分与十六进制）不放行。
        assertFalse(isPrivateOrLoopbackHost("::ffff:8.8.8.8"))
        assertFalse(isPrivateOrLoopbackHost("::ffff:808:808"))
        assertTrue(isCleartextAllowed("https://example.com/v1".toHttpUrl()))
        assertTrue(isCleartextAllowed("https://8.8.8.8/v1".toHttpUrl()))
    }
}
