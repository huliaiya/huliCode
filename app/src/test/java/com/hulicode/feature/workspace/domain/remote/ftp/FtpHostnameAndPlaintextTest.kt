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
        // CN 回退收窄：通配 CN 不认；有 iPAddress SAN 时 CN 不算数。
        assertFalse(ftpsHostnameMatches("nas.local", emptyList(), emptyList(), "*.local"))
        assertFalse(
            ftpsHostnameMatches("nas.local", emptyList(), listOf("192.168.1.10"), "nas.local")
        )
        // 过宽通配 SAN 不认，正常两段后缀通配仍认。
        assertFalse(ftpsHostnameMatches("nas.local", listOf("*.local"), emptyList(), null))
        assertTrue(ftpsHostnameMatches("nas.home.local", listOf("*.home.local"), emptyList(), null))
    }

    @Test
    fun plaintextConfirmation_persistsPerHostPort() {
        val file = File(tmp.root, "ftp-plaintext-confirmed")
        val store = FtpPlaintextConfirmationStore(file)
        assertFalse(store.isConfirmed("192.168.1.10", 21, "alice"))
        store.confirm("192.168.1.10", 21, "alice")
        assertTrue(store.isConfirmed("192.168.1.10", 21, "alice"))
        // 换账号不复用确认（明文口令只发给确认过的账号）。
        assertFalse(store.isConfirmed("192.168.1.10", 21, "bob"))
        assertFalse(store.isConfirmed("192.168.1.10", 21, ""))
        assertEquals(
            listOf(FtpPlaintextConfirmation("192.168.1.10", 21, "alice")),
            store.confirmations()
        )
        // 换端口/主机需重新确认；新实例读回持久化记录。
        assertFalse(store.isConfirmed("192.168.1.10", 2121, "alice"))
        assertFalse(store.isConfirmed("192.168.1.11", 21, "alice"))
        assertTrue(FtpPlaintextConfirmationStore(file).isConfirmed("192.168.1.10", 21, "alice"))
        store.confirm("192.168.1.10", 21, "alice")
        assertEquals(1, file.readLines().filter { it.isNotBlank() }.size)
    }

    @Test
    fun plaintextConfirmation_expiresAndRevokes() {
        val file = File(tmp.root, "ftp-plaintext-confirmed")
        var now = 1_000_000L
        val store = FtpPlaintextConfirmationStore(file, ttlMs = 10_000L, nowMs = { now })
        assertTrue(store.confirm("192.168.1.10", 21, "alice"))
        assertTrue(store.isConfirmed("192.168.1.10", 21, "alice"))
        now += 10_001L
        // 到期自动失效，需重新确认。
        assertFalse(store.isConfirmed("192.168.1.10", 21, "alice"))
        assertTrue(store.confirm("192.168.1.10", 21, "alice"))
        assertTrue(store.isConfirmed("192.168.1.10", 21, "alice"))
        assertTrue(store.revoke("192.168.1.10", 21, "alice"))
        assertFalse(store.isConfirmed("192.168.1.10", 21, "alice"))
    }

    @Test
    fun plaintextConfirmation_sanitizesKeyAndCapsEntries() {
        val file = File(tmp.root, "ftp-plaintext-confirmed")
        val store = FtpPlaintextConfirmationStore(file, maxEntries = 2)
        // 注入形态（换行伪造第二条、空白、路径分隔符、坏端口）一律拒绝且不落盘。
        assertFalse(store.confirm("192.168.1.10\n192.168.1.11:21", 21, "alice"))
        assertFalse(store.confirm("evil host", 21, "alice"))
        assertFalse(store.confirm("../etc", 21, "alice"))
        assertFalse(store.confirm("192.168.1.10", 0, "alice"))
        assertFalse(store.confirm("192.168.1.10", 70000, "alice"))
        assertFalse(file.exists())
        assertTrue(store.confirm("192.168.1.10", 21, "alice"))
        assertTrue(store.confirm("192.168.1.11", 21, "alice"))
        assertTrue(store.confirm("192.168.1.12", 21, "alice"))
        // 上限 2：最早到期的被淘汰，新确认保留。
        assertEquals(2, store.confirmations().size)
        assertTrue(store.isConfirmed("192.168.1.12", 21, "alice"))
    }

    @Test
    fun plaintextConfirmation_legacyAndTamperedLinesIgnored() {
        val file = File(tmp.root, "ftp-plaintext-confirmed")
        // 无到期时间的旧格式行、不绑账号的旧两段行与篡改注入行不采信。
        file.writeText(
            "192.168.1.10:21\n" +
                "192.168.1.10:21\t9999999999999\n" +
                "evil host:21\t9999999999999\n" +
                "192.168.1.11:21\tnot-a-number\n"
        )
        val store = FtpPlaintextConfirmationStore(file)
        assertFalse(store.isConfirmed("192.168.1.10", 21, "alice"))
        assertFalse(store.isConfirmed("192.168.1.11", 21, "alice"))
    }

    @Test
    fun plaintextConfirmation_writeFailureDoesNotCrash() {
        // 父路径是普通文件时 mkdirs/写文件必失败：返回 false 不抛异常。
        val blocker = tmp.newFile("blocker")
        val store = FtpPlaintextConfirmationStore(File(blocker, "ftp-plaintext-confirmed"))
        assertFalse(store.confirm("192.168.1.10", 21, "alice"))
        assertFalse(store.isConfirmed("192.168.1.10", 21, "alice"))
    }
}
