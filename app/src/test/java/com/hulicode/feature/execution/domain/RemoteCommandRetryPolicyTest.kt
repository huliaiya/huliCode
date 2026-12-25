package com.hulicode.feature.execution.domain

import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException

class RemoteCommandRetryPolicyTest {

    // ── 只读判定 ──

    @Test
    fun `plain read commands are retryable`() {
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("cat /etc/hosts"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("ls -la /data/home"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("pwd"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("echo hello world"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("rg pattern ."))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("grep -i pattern file"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("tail -f /var/log/syslog"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("wc -l notes.md"))
    }

    @Test
    fun `compound and chained reads are retryable`() {
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("ls -la && pwd"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("cd /tmp && cat notes.md"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("git status | wc -l"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("ps aux | grep java"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("FOO=bar ls /tmp"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("true"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand(""))
    }

    @Test
    fun `read-only git subcommands are retryable`() {
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("git status --porcelain"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("git log --oneline -5"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("git diff HEAD~1 -- src/"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("git remote -v"))
        assertTrue(RemoteCommandRetryPolicy.isReadOnlyCommand("git rev-parse HEAD"))
    }

    @Test
    fun `writes and ambiguous commands are not retryable`() {
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("rm -rf /tmp/x"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("mkdir -p /tmp/d"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("git commit -m 'x'"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("git push origin main"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("git branch feature"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("git checkout main"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("echo hi > /tmp/out"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("cat < /etc/hosts"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("python3 script.py"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("sh -c 'echo hi'"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("find . -name '*.tmp' -delete"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("cat a | bash"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("sed -i 's/a/b/' f"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("curl https://example.com"))
        assertFalse(RemoteCommandRetryPolicy.isReadOnlyCommand("echo \$(rm -rf /)"))
    }

    // ── 重试判定 ──

    @Test
    fun `retry depends on started flag for writes`() {
        assertTrue(RemoteCommandRetryPolicy.canRetry("cat f", commandStarted = true))
        assertTrue(RemoteCommandRetryPolicy.canRetry("rm -rf x", commandStarted = false))
        assertFalse(RemoteCommandRetryPolicy.canRetry("rm -rf x", commandStarted = true))
        assertTrue(RemoteCommandRetryPolicy.canRetry("git push", commandStarted = false))
        assertFalse(RemoteCommandRetryPolicy.canRetry("git push", commandStarted = true))
    }

    // ── 传输断开识别 ──

    @Test
    fun `transport exceptions are recognised`() {
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(TransportException("Broken transport")))
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(ConnectionException("Broken transport")))
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(EOFException()))
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(IOException("Connection reset by peer")))
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(IOException("Socket closed")))
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(IllegalStateException("SSH 未连接")))
    }

    @Test
    fun `nested causes are searched`() {
        val wrapped = RuntimeException("outer", RuntimeException("mid", EOFException("inner")))
        assertTrue(RemoteCommandRetryPolicy.isTransportLost(wrapped))
    }

    @Test
    fun `unrelated errors are not transport loss`() {
        assertFalse(RemoteCommandRetryPolicy.isTransportLost(IOException("No such file or directory")))
        assertFalse(RemoteCommandRetryPolicy.isTransportLost(RuntimeException("boom")))
        assertFalse(RemoteCommandRetryPolicy.isTransportLost(IllegalStateException("命令不存在")))
    }

    @Test
    fun `cause chain search is bounded`() {
        var deep: Throwable = EOFException()
        repeat(8) { deep = RuntimeException("level", deep) }
        assertFalse(RemoteCommandRetryPolicy.isTransportLost(deep))
    }
}
