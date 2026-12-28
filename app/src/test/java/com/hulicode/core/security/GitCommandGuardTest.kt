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
            "submodule.recurse=false", "http.sslVerify=true",
            // plain http.* 钉死（无 URL 段此前漏口）。
            "http.proxy=", "http.sslCAInfo=/etc/ssl/certs/ca-certificates.crt",
            "http.sslCAPath=/etc/ssl/certs", "http.extraHeader=",
            "http.cookieFile=/dev/null", "http.saveCookies=false",
            "core.worktree=", "interactive.diffFilter=cat",
            "pull.twohead=ort", "pull.octopus=octopus", "merge.default=ort",
            "log.showSignature=false", "log.diffMerges=off",
            "log.follow=false", "gpg.ssh.defaultKeyCommand=",
            "gpg.program=gpg", "gpg.ssh.program=ssh-keygen"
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
    fun plainHttpAndNamedWildcardKeysDetected() {
        // P1-4：plain http.* 与点名通配键预检全覆盖。
        for (key in listOf(
            "http.proxy", "http.sslcainfo", "http.sslcapath",
            "http.extraheader", "http.cookiefile", "http.sslverify",
            "https.proxy", "remote.origin.vcs", "remote.origin.uploadpack",
            "remote.origin.receivepack", "branch.main.mergeoptions",
            "core.worktree", "include.path", "includeif.gitdir:/x/.path",
            "gpg.ssh.defaultkeycommand", "interactive.difffilter",
            "pull.twohead", "alias.evil"
        )) {
            val value = if (key == "alias.evil") "!evil" else "evil"
            assertTrue(key, GitCommandGuard.isDangerousConfigKey(key, value))
        }
        // 内置合并策略与空值不误杀。
        assertFalse(GitCommandGuard.isDangerousConfigKey("pull.twohead", "ort"))
        assertFalse(GitCommandGuard.isDangerousConfigKey("http.proxy", ""))
        assertFalse(GitCommandGuard.isDangerousConfigKey("core.worktree", ""))
        assertTrue(GitCommandGuard.isDangerousConfigKey("http.savecookies", "true"))
    }

    @Test
    fun agentEnvOverridesPinExecutionKeys() {
        // P1-6：agent env 钉死 log.showSignature/gpg 程序等单值执行键。
        val pairs = GitCommandGuard.agentEnvConfigOverrides("/root/.hulicode/helper")
        for (pair in listOf(
            "credential.helper" to "",
            "credential.helper" to "/root/.hulicode/helper",
            "core.fsmonitor" to "false",
            "log.showSignature" to "false",
            "log.diffMerges" to "off",
            "log.follow" to "false",
            "gpg.program" to "gpg",
            "gpg.openpgp.program" to "gpg",
            "gpg.ssh.program" to "ssh-keygen",
            "gpg.x509.program" to "gpgsm",
            "gpg.ssh.defaultKeyCommand" to "",
            "interactive.diffFilter" to "cat",
            "protocol.ext.allow" to "never"
        )) {
            assertTrue(pair.toString(), pair in pairs)
        }
        // 无 helper 时不碰 credential.helper（远程用户自己的 helper 保留）。
        assertTrue(
            GitCommandGuard.agentEnvConfigOverrides(null)
                .none { it.first == "credential.helper" }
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
