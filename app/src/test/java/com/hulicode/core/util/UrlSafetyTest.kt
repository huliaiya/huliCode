package com.hulicode.core.util

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UrlSafetyTest {

    @Test
    fun rejectsPrivateReservedAndObfuscated() {
        val blocked = listOf(
            "http://127.0.0.1/admin",
            "http://10.0.0.5/",
            "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/",
            "http://100.64.0.1/",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://[fe80::1]/",
            "http://2130706433/",
            "http://0x7f000001/",
            "http://0177.0.0.1/",
            "http://127.1/",
            "http://localhost:8080/",
            "http://printer.local/",
            "https://user:pass@8.8.8.8/",
            "file:///etc/passwd",
            "gopher://8.8.8.8/",
            // NAT64 / Teredo / IPv4-compatible 内嵌私网地址
            "http://[64:ff9b::127.0.0.1]/",
            "http://[64:ff9b::a00:1]/",
            "http://[2001:0:7f00:1::]/",
            "http://[::127.0.0.1]/"
        )
        blocked.forEach { assertNotNull(it, UrlSafety.rejectReason(it)) }
    }

    @Test
    fun allowsPublicIpLiteral() {
        assertNull(UrlSafety.rejectReason("https://8.8.8.8/file.zip"))
        assertNull(UrlSafety.rejectReason("http://1.1.1.1/"))
    }

    @Test(expected = java.io.IOException::class)
    fun pinnedClient_rejectsPrivateTarget() {
        UrlSafety.pinnedClient(okhttp3.OkHttpClient(), "http://127.0.0.1/admin")
    }

    @Test
    fun pinnedClient_pinsValidatedAddresses() {
        val client = UrlSafety.pinnedClient(okhttp3.OkHttpClient(), "https://8.8.8.8/file.zip")
        val addresses = client.dns.lookup("8.8.8.8")
        org.junit.Assert.assertEquals(listOf("8.8.8.8"), addresses.map { it.hostAddress })
    }

    @Test
    fun dnsFailureFailsClosed() {
        // 不存在的域名解析失败必须拒绝（此前放行，存在 rebinding 窗口）。
        assertNotNull(
            UrlSafety.rejectReason("https://nonexistent.invalid.example-xyz-12345.com/")
        )
    }
}
