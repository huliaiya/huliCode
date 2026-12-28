package com.hulicode.feature.execution.domain
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSshConnectionCredentialScopeTest {

    private fun connection(roots: Set<String>, home: String): RemoteSshConnection {
        val connection = RemoteSshConnection(
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true)
        )
        setPrivate(connection, "gitCredentialWorkspaceRoots", roots)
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
    fun explicitWorkspaceOnlyInheritsCredentialForMatchingInjectedRoot() {
        val connection = connection(setOf("/srv/a", "/srv/b"), "/home/user")

        val scoped = connection.gitCredentialEnvironmentPrefix("/srv/a/src")
        assertTrue(scoped.contains("GIT_CONFIG_COUNT=$((__hulicode_git_config_base + 18))"))
        assertTrue(scoped.contains("gitdir:/srv/a/.path"))
        assertTrue(scoped.contains("/home/user/.hulicode/gitconfig.credential"))
        assertFalse(scoped.contains("/srv/b"))
        // 不无条件覆盖用户已有 GIT_CONFIG_*：已有计数先消毒、键追加其后。
        assertTrue(scoped.contains("case \"\${GIT_CONFIG_COUNT:-}\""))
        assertTrue(scoped.contains("GIT_CONFIG_KEY_$((__hulicode_git_config_base + 0))"))

        val root = connection.gitCredentialEnvironmentPrefix("/srv/b")
        assertTrue(root.contains("gitdir:/srv/b/.path"))
        assertTrue(root.contains("GIT_CONFIG_COUNT=$((__hulicode_git_config_base + 18))"))

        // 范围外不带凭据，但安全钉死（log.showSignature/gpg 程序/
        // GIT_PAGER）无条件注入，防自动放行 git 被仓库 config 执行。
        val other = connection.gitCredentialEnvironmentPrefix("/srv/other")
        assertFalse(other.contains("gitconfig.credential"))
        assertFalse(other.contains("credential.helper"))
        assertTrue(other.contains("log.showSignature"))
        assertTrue(other.contains("gpg.program"))
        assertTrue(other.contains("GIT_PAGER=cat"))
    }

    @Test
    fun absentWorkspaceArgumentKeepsAllSuccessfullyInjectedRoots() {
        val connection = connection(setOf("/srv/a", "/srv/b"), "/home/user")

        val prefix = connection.gitCredentialEnvironmentPrefix()

        assertTrue(prefix.contains("GIT_CONFIG_COUNT=$((__hulicode_git_config_base + 19))"))
        assertTrue(prefix.contains("gitdir:/srv/a/.path"))
        assertTrue(prefix.contains("gitdir:/srv/b/.path"))
    }

    @Test
    fun noInjectedRootsProducesNoCredentialEnvironment() {
        val connection = connection(emptySet(), "/home/user")

        // 无凭据注入时不带 credential 键，但安全钉死仍在。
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