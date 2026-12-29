package com.hulicode.feature.execution.domain
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSshConnectionCredentialScopeTest {

    private fun connection(injected: Boolean, home: String): RemoteSshConnection {
        val connection = RemoteSshConnection(
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true)
        )
        setPrivate(connection, "gitCredentialsInjected", injected)
        setPrivate(connection, "remoteHome", home)
        return connection
    }

    private fun setPrivate(target: Any, name: String, value: Any) {
        RemoteSshConnection::class.java.getDeclaredField(name).apply {
            isAccessible = true
            set(target, value)
        }
    }

    @Test
    fun injectedCredentialAppliesInAnyDirectory() {
        val connection = connection(injected = true, home = "/home/user")

        // 自动注入默认开后任意目录都带凭据：不再限定工作区根，
        // AI shell 在任意仓库 git push 都能命中 helper。
        for (path in listOf("/srv/a/src", "/srv/b", "/srv/other", "/tmp/repo")) {
            val prefix = connection.gitCredentialEnvironmentPrefix(path)
            assertTrue(prefix.contains("GIT_CONFIG_COUNT=$((__hulicode_git_config_base + 18))"))
            assertTrue(prefix.contains("include.path"))
            assertTrue(prefix.contains("/home/user/.hulicode/gitconfig.credential"))
            assertFalse(prefix.contains("gitdir:"))
        }
        // 不无条件覆盖用户已有 GIT_CONFIG_*：已有计数先消毒、键追加其后。
        val prefix = connection.gitCredentialEnvironmentPrefix("/srv/a/src")
        assertTrue(prefix.contains("case \"\${GIT_CONFIG_COUNT:-}\""))
        assertTrue(prefix.contains("GIT_CONFIG_KEY_$((__hulicode_git_config_base + 0))"))
        // 安全钉死仍在。
        assertTrue(prefix.contains("log.showSignature"))
        assertTrue(prefix.contains("gpg.program"))
        assertTrue(prefix.contains("GIT_PAGER=cat"))
    }

    @Test
    fun absentWorkspaceArgumentAlsoCarriesCredential() {
        val connection = connection(injected = true, home = "/home/user")

        val prefix = connection.gitCredentialEnvironmentPrefix()

        assertTrue(prefix.contains("GIT_CONFIG_COUNT=$((__hulicode_git_config_base + 18))"))
        assertTrue(prefix.contains("/home/user/.hulicode/gitconfig.credential"))
    }

    @Test
    fun notInjectedProducesNoCredentialEnvironment() {
        val connection = connection(injected = false, home = "/home/user")

        // 未注入/已撤销时不带 credential 键，但安全钉死仍在。
        val prefix = connection.gitCredentialEnvironmentPrefix()
        assertFalse(prefix.contains("credential.helper"))
        assertFalse(prefix.contains("gitconfig.credential"))
        assertTrue(prefix.contains("GIT_CONFIG_COUNT=$((__hulicode_git_config_base + 16))"))
        assertTrue(prefix.contains("log.showSignature"))
        assertFalse(
            connection.gitCredentialEnvironmentPrefix("/srv/a")
                .contains("credential.helper")
        )
    }
}
