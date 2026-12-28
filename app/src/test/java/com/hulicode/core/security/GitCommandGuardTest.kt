package com.hulicode.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitCommandGuardTest {

    @Test
    fun commandOverridesAllNamedCommandKeys() {
        val cmd = GitCommandGuard.command(
            listOf("pull"), dashC = "/tmp/repo", credentialHelper = "/root/.hulicode/helper"
        )
        for (key in listOf(
            "core.hooksPath=/dev/null", "core.fsmonitor=false",
            "core.sshCommand=ssh -oBatchMode=yes", "core.askPass=/bin/false",
            "core.gitProxy=", "credential.helper=", "credential.helper=/root/.hulicode/helper",
            "protocol.ext.allow=never", "protocol.fd.allow=never",
            "submodule.recurse=false", "http.sslVerify=true"
        )) {
            assertTrue("missing $key in $cmd", key in cmd)
        }
        // credential 重置必须在挂自己的 helper 之前。
        assertTrue(
            cmd.indexOf("credential.helper='") < cmd.indexOf("credential.helper=/root") ||
                cmd.indexOf("credential.helper=") < cmd.indexOf("credential.helper=/root")
        )
        assertTrue("GIT_TERMINAL_PROMPT=0" in cmd)
        assertTrue("GIT_ASKPASS=/bin/false" in cmd)
    }

    @Test
    fun dangerousWildcardKeysDetectedInLocalScopeOnly() {
        val scan = """
            local${'\t'}filter.evil.clean=evil %f
            local${'\t'}merge.evil.driver=evil %O %A %B
            local${'\t'}diff.evil.textconv=evil
            local${'\t'}credential.https://example.com.helper=!evil
            local${'\t'}url.https://evil.example/.insteadof=https://github.com/
            local${'\t'}remote.origin.proxy=evil
            local${'\t'}http.https://example.com.sslverify=false
            local${'\t'}filter.lfs.clean=git-lfs clean -- %f
            local${'\t'}filter.lfs.process=git-lfs filter-process
            local${'\t'}core.hookspath=/tmp/hooks
            global${'\t'}filter.evil.clean=evil %f
            command${'\t'}credential.helper=/root/.hulicode/git-credential-hulicode
            local${'\t'}remote.origin.url=https://github.com/a/b.git
        """.trimIndent()
        val dangerous = GitCommandGuard.dangerousConfigKeys(scan)
        assertEquals(
            setOf(
                "filter.evil.clean", "merge.evil.driver", "diff.evil.textconv",
                "credential.https://example.com.helper",
                "url.https://evil.example/.insteadof", "remote.origin.proxy",
                "http.https://example.com.sslverify"
            ),
            dangerous.toSet()
        )
    }

    @Test
    fun knownSafeLfsAndPlainKeysNotDangerous() {
        assertFalse(GitCommandGuard.isDangerousConfigKey("filter.lfs.smudge", "git-lfs smudge -- %f"))
        assertTrue(GitCommandGuard.isDangerousConfigKey("filter.lfs.clean", "evil %f"))
        assertFalse(GitCommandGuard.isDangerousConfigKey("user.name", "huli"))
        assertFalse(GitCommandGuard.isDangerousConfigKey("submodule.x.update", "checkout"))
        assertTrue(GitCommandGuard.isDangerousConfigKey("submodule.x.update", "!evil"))
        assertTrue(GitCommandGuard.isDangerousConfigKey("protocol.ext.allow", "always"))
        assertFalse(GitCommandGuard.isDangerousConfigKey("protocol.ext.allow", "never"))
    }
}
