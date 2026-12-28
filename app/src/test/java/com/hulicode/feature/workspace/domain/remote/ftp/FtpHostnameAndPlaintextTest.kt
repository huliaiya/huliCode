package com.hulicode.feature.workspace.domain.remote.ftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FtpHostnameAndPlaintextTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun hostname_exactSanMatchesAndMismatchRejected() {
        assertTrue(ftpsHostnameMatches("ftp.example.com", listOf("ftp.example.com"), emptyList(), null))
        assertTrue(ftpsHostnameMatches("FTP.Example.COM.", listOf("ftp.example.com"), emptyList(), null))
        // 任意域名有效证书冒充目标：SAN 不含目标主机必须拒绝。
        assertFalse(ftpsHostnameMatches("ftp.example.com", listOf("evil.example"), emptyList(), "ftp.example.com"))
    }

    @Test
    fun hostname_wildcardMatchesOneLabelOnly() {
        assertTrue(ftpsHostnameMatches("a.example.com", listOf("*.example.com"), emptyList(), null))
        assertFalse(ftpsHostnameMatches("example.com", listOf("*.example.com"), emptyList(), null))
        assertFalse(ftpsHostnameMatches("a.b.example.com", listOf("*.example.com"), emptyList(), null))
    }

    @Test
    fun hostname_ipTargetRequiresIpSan() {
        assertTrue(ftpsHostnameMatches("192.168.1.10", emptyList(), listOf("192.168.1.10"), null))
        assertFalse(ftpsHostnameMatches("192.168.1.10", listOf("192.168.1.10"), emptyList(), "192.168.1.10"))
        assertTrue(ftpsHostnameMatches("::1", emptyList(), listOf("0:0:0:0:0:0:0:1"), null))
        assertFalse(ftpsHostnameMatches("192.168.1.10", emptyList(), listOf("192.168.1.11"), null))
    }

    @Test
    fun hostname_cnOnlyWhenNoDnsSan() {
        assertTrue(ftpsHostnameMatches("nas.local", emptyList(), emptyList(), "nas.local"))
        assertFalse(ftpsHostnameMatches("nas.local", listOf("other.local"), emptyList(), "nas.local"))
        assertFalse(ftpsHostnameMatches("nas.local", emptyList(), emptyList(), null))
    }

    @Test
    fun plaintextConfirmation_persistsPerHostPort() {
        val file = File(tmp.root, "ftp-plaintext-confirmed")
        val store = FtpPlaintextConfirmationStore(file)
        assertFalse(store.isConfirmed("192.168.1.10", 21))
        store.confirm("192.168.1.10", 21)
        assertTrue(store.isConfirmed("192.168.1.10", 21))
        // 换端口/主机需重新确认；新实例读回持久化记录。
        assertFalse(store.isConfirmed("192.168.1.10", 2121))
        assertFalse(store.isConfirmed("192.168.1.11", 21))
        assertTrue(FtpPlaintextConfirmationStore(file).isConfirmed("192.168.1.10", 21))
        store.confirm("192.168.1.10", 21)
        assertEquals(1, file.readLines().filter { it.isNotBlank() }.size)
    }
}
